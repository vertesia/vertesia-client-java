package io.vertesia.webhooks;

import static io.vertesia.webhooks.WebhookSignatures.HEADER_ACCOUNT_ID;
import static io.vertesia.webhooks.WebhookSignatures.HEADER_DELIVERY_ID;
import static io.vertesia.webhooks.WebhookSignatures.HEADER_KEY_ID;
import static io.vertesia.webhooks.WebhookSignatures.HEADER_PROJECT_ID;
import static io.vertesia.webhooks.WebhookSignatures.HEADER_SIGNATURE;
import static io.vertesia.webhooks.WebhookSignatures.HEADER_TIMESTAMP;
import static io.vertesia.webhooks.WebhookSignatures.KEY_SIGNATURE_VERSION;

import io.vertesia.webhooks.WebhookVerificationResult.Reason;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Verifies the public-key signature every webhook from Vertesia carries.
 *
 * <p>The signature is ES256 (the 64-byte {@code r || s} form, base64url) over {@code
 * v1a.<timestamp>.<delivery id>.<account id>.<project id>.<hex SHA-256 of the raw body>}, by the key
 * of the STS JWKS named by the key-id header. When a request names a key the key set does not have,
 * the verifier asks its {@link WebhookKeySource} to refresh once and verifies again.
 *
 * <pre>{@code
 * WebhookVerifier verifier = WebhookVerifier.builder()
 *         .keys(WebhookJwksProvider.forSts("https://sts.us1.vertesia.io"))
 *         .expectedProjectId("your-project-id")
 *         .build();
 * WebhookVerificationResult result = verifier.verify(rawBody, request::getHeader);
 * }</pre>
 *
 * <p>Always pass the raw request body bytes: a body that was parsed and serialized again does not
 * verify. A verifier is thread-safe.
 */
public final class WebhookVerifier {
    private static final WebhookJwks NO_KEYS = new WebhookJwks(List.of());

    private final WebhookKeySource keys;
    private final String expectedProjectId;
    private final String expectedAccountId;
    private final Duration tolerance;
    private final Clock clock;

    private WebhookVerifier(Builder builder) {
        this.keys = Objects.requireNonNull(builder.keys, "keys");
        this.expectedProjectId = builder.expectedProjectId;
        this.expectedAccountId = builder.expectedAccountId;
        this.tolerance = builder.tolerance;
        this.clock = builder.clock;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Verifies a request whose headers are in a map, such as {@code Map<String, String>} or {@code
     * Map<String, List<String>>}. Header names are matched case-insensitively.
     *
     * @throws WebhookJwksException when the key set cannot be obtained
     */
    public WebhookVerificationResult verify(byte[] body, Map<String, ?> headers) {
        return verify(body, WebhookSignatures.lookup(headers));
    }

    /**
     * Verifies a request whose headers are read by a function, such as {@code
     * HttpServletRequest::getHeader}. The function must match header names case-insensitively.
     *
     * @throws WebhookJwksException when the key set cannot be obtained
     */
    public WebhookVerificationResult verify(byte[] body, Function<String, String> headers) {
        Objects.requireNonNull(body, "body");
        Objects.requireNonNull(headers, "headers");
        Instant now = clock.instant();
        // Reject what fails without a key first, so that such requests never make the key source
        // fetch: the headers, timestamp and tenant, then the shape of the signature, which the key
        // check decodes only once it has the key (the reasons follow the TypeScript order).
        WebhookVerificationResult result = verify(body, headers, NO_KEYS, now);
        if (result.reason() != Reason.UNKNOWN_KEY) {
            return result;
        }
        String signature =
                WebhookSignatures.splitSignature(
                        WebhookSignatures.header(headers, HEADER_SIGNATURE), KEY_SIGNATURE_VERSION);
        if (!wellFormedSignature(signature)) {
            return WebhookVerificationResult.invalid(Reason.INVALID_SIGNATURE);
        }
        result = verify(body, headers, keys.keys(false), now);
        if (result.reason() != Reason.UNKNOWN_KEY) {
            return result;
        }
        return verify(body, headers, keys.keys(true), now);
    }

    /** Whether the signature is the base64url of 64 bytes, the {@code r || s} form of ES256. */
    private static boolean wellFormedSignature(String signature) {
        if (signature == null) {
            return false;
        }
        try {
            return WebhookSignatures.base64Url(signature).length == 64;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private WebhookVerificationResult verify(
            byte[] body, Function<String, String> headers, WebhookJwks jwks, Instant now) {
        String signatureHeader = WebhookSignatures.header(headers, HEADER_SIGNATURE);
        String keyId = WebhookSignatures.header(headers, HEADER_KEY_ID);
        String timestampHeader = WebhookSignatures.header(headers, HEADER_TIMESTAMP);
        String deliveryId = WebhookSignatures.header(headers, HEADER_DELIVERY_ID);
        String accountId = WebhookSignatures.header(headers, HEADER_ACCOUNT_ID);
        String projectId = WebhookSignatures.header(headers, HEADER_PROJECT_ID);
        if (signatureHeader == null
                || keyId == null
                || timestampHeader == null
                || deliveryId == null
                || accountId == null
                || projectId == null) {
            return WebhookVerificationResult.invalid(Reason.MISSING_HEADER);
        }

        String signature = WebhookSignatures.splitSignature(signatureHeader, KEY_SIGNATURE_VERSION);
        if (signature == null) {
            return WebhookVerificationResult.invalid(Reason.UNSUPPORTED_VERSION);
        }
        Object timestamp = WebhookSignatures.checkTimestamp(timestampHeader, now, tolerance);
        if (timestamp instanceof Reason reason) {
            return WebhookVerificationResult.invalid(reason);
        }
        if (expectedProjectId != null && !expectedProjectId.equals(projectId)) {
            return WebhookVerificationResult.invalid(Reason.PROJECT_MISMATCH);
        }
        if (expectedAccountId != null && !expectedAccountId.equals(accountId)) {
            return WebhookVerificationResult.invalid(Reason.ACCOUNT_MISMATCH);
        }

        WebhookJwks.Key key = jwks.findSigningKey(keyId);
        if (key == null) {
            return WebhookVerificationResult.invalid(Reason.UNKNOWN_KEY);
        }
        long seconds = (Long) timestamp;
        byte[] input =
                WebhookSignatures.signingInput(seconds, deliveryId, accountId, projectId, body);
        if (!verifyEs256(WebhookJwks.publicKey(key), signature, input)) {
            return WebhookVerificationResult.invalid(Reason.INVALID_SIGNATURE);
        }
        return WebhookVerificationResult.verified(deliveryId, accountId, projectId, keyId, seconds);
    }

    private static boolean verifyEs256(ECPublicKey publicKey, String signature, byte[] input) {
        if (publicKey == null) {
            return false;
        }
        byte[] raw;
        try {
            raw = WebhookSignatures.base64Url(signature);
        } catch (IllegalArgumentException e) {
            return false;
        }
        // ES256 signatures are the 64-byte r || s form of JWS, never ASN.1 DER.
        if (raw.length != 64) {
            return false;
        }
        try {
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(publicKey);
            verifier.update(input);
            return verifier.verify(toDer(raw));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    /** The ASN.1 DER {@code SEQUENCE { INTEGER r, INTEGER s }} of a raw {@code r || s} signature. */
    static byte[] toDer(byte[] raw) {
        byte[] r = new BigInteger(1, Arrays.copyOfRange(raw, 0, 32)).toByteArray();
        byte[] s = new BigInteger(1, Arrays.copyOfRange(raw, 32, 64)).toByteArray();
        ByteArrayOutputStream der = new ByteArrayOutputStream(72);
        der.write(0x30);
        der.write(4 + r.length + s.length);
        der.write(0x02);
        der.write(r.length);
        der.writeBytes(r);
        der.write(0x02);
        der.write(s.length);
        der.writeBytes(s);
        return der.toByteArray();
    }

    public static final class Builder {
        private WebhookKeySource keys;
        private String expectedProjectId;
        private String expectedAccountId;
        private Duration tolerance = WebhookSignatures.DEFAULT_TOLERANCE;
        private Clock clock = Clock.systemUTC();

        private Builder() {}

        /** Usually a {@link WebhookJwksProvider}; a fixed {@link WebhookJwks} in tests. */
        public Builder keys(WebhookKeySource keys) {
            this.keys = Objects.requireNonNull(keys);
            return this;
        }

        /**
         * Rejects a request signed for another project. Strongly recommended: every Vertesia
         * project's webhooks are signed by the same regional key. Null is refused, so that a missing
         * setting cannot silently turn the check off: to skip it, do not call this method.
         */
        public Builder expectedProjectId(String expectedProjectId) {
            this.expectedProjectId = Objects.requireNonNull(expectedProjectId, "expectedProjectId");
            return this;
        }

        /** Rejects a request signed for another account. Null is refused. */
        public Builder expectedAccountId(String expectedAccountId) {
            this.expectedAccountId = Objects.requireNonNull(expectedAccountId, "expectedAccountId");
            return this;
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

        public WebhookVerifier build() {
            return new WebhookVerifier(this);
        }
    }
}
