package io.vertesia.webhooks;

import static io.vertesia.webhooks.WebhookSignatures.HEADER_DELIVERY_ID;
import static io.vertesia.webhooks.WebhookSignatures.HEADER_HMAC_SIGNATURE;
import static io.vertesia.webhooks.WebhookSignatures.HEADER_HMAC_TIMESTAMP;
import static io.vertesia.webhooks.WebhookSignatures.HMAC_SIGNATURE_VERSION;

import io.vertesia.webhooks.WebhookVerificationResult.Reason;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Verifies the HMAC signature of the deliveries of a signed event subscription.
 *
 * <p>{@code X-Vertesia-Signature} is {@code v1=} and the hex HMAC-SHA256 of {@code
 * <X-Vertesia-Timestamp>.<X-Vertesia-Delivery-Id>.<raw body>}, keyed by the subscription signing
 * secret exactly as Vertesia showed it ({@code whsec_} prefix included). A verifier is thread-safe.
 */
public final class WebhookHmacVerifier {
    private final byte[] secret;
    private final Duration tolerance;
    private final Clock clock;

    private WebhookHmacVerifier(Builder builder) {
        this.secret = builder.secret;
        this.tolerance = builder.tolerance;
        this.clock = builder.clock;
    }

    /** A verifier for the given subscription signing secret. */
    public static WebhookHmacVerifier of(String secret) {
        return builder(secret).build();
    }

    public static Builder builder(String secret) {
        return new Builder(secret);
    }

    /** Verifies a request whose headers are in a map; names are matched case-insensitively. */
    public WebhookVerificationResult verify(byte[] body, Map<String, ?> headers) {
        return verify(body, WebhookSignatures.lookup(headers));
    }

    /** Verifies a request whose headers are read by a case-insensitive function. */
    public WebhookVerificationResult verify(byte[] body, Function<String, String> headers) {
        Objects.requireNonNull(body, "body");
        String signatureHeader = WebhookSignatures.header(headers, HEADER_HMAC_SIGNATURE);
        String timestampHeader = WebhookSignatures.header(headers, HEADER_HMAC_TIMESTAMP);
        String deliveryId = WebhookSignatures.header(headers, HEADER_DELIVERY_ID);
        if (signatureHeader == null || timestampHeader == null || deliveryId == null) {
            return WebhookVerificationResult.invalid(Reason.MISSING_HEADER);
        }
        String signature =
                WebhookSignatures.splitSignature(signatureHeader, HMAC_SIGNATURE_VERSION);
        if (signature == null) {
            return WebhookVerificationResult.invalid(Reason.UNSUPPORTED_VERSION);
        }
        Instant now = clock.instant();
        Object timestamp = WebhookSignatures.checkTimestamp(timestampHeader, now, tolerance);
        if (timestamp instanceof Reason reason) {
            return WebhookVerificationResult.invalid(reason);
        }
        // A delivery id never holds a dot, and one would make the boundary between it and the body
        // ambiguous.
        if (deliveryId.indexOf('.') >= 0) {
            return WebhookVerificationResult.invalid(Reason.INVALID_SIGNATURE);
        }
        byte[] provided;
        try {
            provided = HexFormat.of().parseHex(signature);
        } catch (IllegalArgumentException e) {
            return WebhookVerificationResult.invalid(Reason.INVALID_SIGNATURE);
        }
        byte[] expected;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update((timestampHeader + "." + deliveryId + ".").getBytes(StandardCharsets.UTF_8));
            expected = mac.doFinal(body);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
        if (!MessageDigest.isEqual(provided, expected)) {
            return WebhookVerificationResult.invalid(Reason.INVALID_SIGNATURE);
        }
        return new WebhookVerificationResult(
                true, null, deliveryId, null, null, null, (Long) timestamp);
    }

    public static final class Builder {
        private final byte[] secret;
        private Duration tolerance = WebhookSignatures.DEFAULT_TOLERANCE;
        private Clock clock = Clock.systemUTC();

        private Builder(String secret) {
            if (secret == null || secret.isEmpty()) {
                throw new IllegalArgumentException("secret is required");
            }
            this.secret = secret.getBytes(StandardCharsets.UTF_8);
        }

        /** Accepted difference between the signature timestamp and the clock; 15 minutes by default. */
        public Builder tolerance(Duration tolerance) {
            this.tolerance = Objects.requireNonNull(tolerance);
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        public WebhookHmacVerifier build() {
            return new WebhookHmacVerifier(this);
        }
    }
}
