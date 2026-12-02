package io.vertesia.webhooks;

import io.vertesia.webhooks.WebhookVerificationResult.Reason;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Collection;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Map;
import java.util.function.Function;

/**
 * Header names, constants and the signed input of the webhook signatures of Vertesia.
 *
 * <p>Every webhook Vertesia sends, event-subscription deliveries and workflow notifications
 * ({@code notify_endpoints}) alike, carries a public-key signature ({@code v1a}): ECDSA P-256 with
 * SHA-256 by the key of the region's token server (STS). Verify it with {@link WebhookVerifier}.
 * Event subscriptions with signing enabled also carry an HMAC-SHA256 signature ({@code v1}): verify
 * it with {@link WebhookHmacVerifier}.
 */
public final class WebhookSignatures {
    /** {@code v1a=<base64url signature>}. Header names are case-insensitive. */
    public static final String HEADER_SIGNATURE = "X-Vertesia-Webhook-Signature";

    /** The {@code kid} of the STS key that signed, as listed in the STS JWKS. */
    public static final String HEADER_KEY_ID = "X-Vertesia-Webhook-Key-Id";

    /** Unix time in seconds when the request was signed. */
    public static final String HEADER_TIMESTAMP = "X-Vertesia-Webhook-Timestamp";

    /** Stable across the retries of one delivery: deduplicate on it. */
    public static final String HEADER_DELIVERY_ID = "X-Vertesia-Delivery-Id";

    public static final String HEADER_ACCOUNT_ID = "X-Vertesia-Account-Id";
    public static final String HEADER_PROJECT_ID = "X-Vertesia-Project-Id";

    /** {@code v1=<hex HMAC-SHA256>}, on deliveries of signed event subscriptions. */
    public static final String HEADER_HMAC_SIGNATURE = "X-Vertesia-Signature";

    /** Unix time in seconds when the delivery started, signed by the HMAC scheme. */
    public static final String HEADER_HMAC_TIMESTAMP = "X-Vertesia-Timestamp";

    public static final String KEY_SIGNATURE_VERSION = "v1a";
    public static final String HMAC_SIGNATURE_VERSION = "v1";

    /** Accepted difference between a signature timestamp and the receiver clock. */
    public static final Duration DEFAULT_TOLERANCE = Duration.ofMinutes(15);

    private WebhookSignatures() {}

    /**
     * The exact bytes the public-key scheme signs: {@code
     * v1a.<timestamp>.<delivery id>.<account id>.<project id>.<lower-case hex SHA-256 of the body>}.
     */
    public static byte[] signingInput(
            long timestamp, String deliveryId, String accountId, String projectId, byte[] body) {
        String input =
                String.join(
                        ".",
                        KEY_SIGNATURE_VERSION,
                        Long.toString(timestamp),
                        deliveryId,
                        accountId,
                        projectId,
                        HexFormat.of().formatHex(sha256(body)));
        return input.getBytes(StandardCharsets.UTF_8);
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** Reads headers case-insensitively from a map whose values are strings, lists or arrays. */
    static Function<String, String> lookup(Map<String, ?> headers) {
        return name -> {
            for (Map.Entry<String, ?> entry : headers.entrySet()) {
                if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) {
                    return first(entry.getValue());
                }
            }
            return null;
        };
    }

    private static String first(Object value) {
        if (value instanceof Collection<?> values) {
            Iterator<?> iterator = values.iterator();
            return iterator.hasNext() ? first(iterator.next()) : null;
        }
        if (value instanceof Object[] values) {
            return values.length > 0 ? first(values[0]) : null;
        }
        return value == null ? null : value.toString();
    }

    /** A header value, or null when it is missing or empty. */
    static String header(Function<String, String> headers, String name) {
        String value = headers.apply(name);
        return value == null || value.isEmpty() ? null : value;
    }

    /** The signature of {@code <version>=<signature>}, or null for another version. */
    static String splitSignature(String value, String version) {
        int separator = value.indexOf('=');
        if (separator <= 0 || !value.substring(0, separator).trim().equals(version)) {
            return null;
        }
        String signature = value.substring(separator + 1).trim();
        return signature.isEmpty() ? null : signature;
    }

    /** The timestamp in seconds, or the reason it is rejected. */
    static Object checkTimestamp(String value, Instant now, Duration tolerance) {
        if (value.isEmpty() || value.length() > 12) {
            return Reason.INVALID_TIMESTAMP;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return Reason.INVALID_TIMESTAMP;
            }
        }
        long timestamp = Long.parseLong(value);
        if (Math.abs(now.getEpochSecond() - timestamp) > tolerance.getSeconds()) {
            return Reason.TIMESTAMP_OUT_OF_TOLERANCE;
        }
        return timestamp;
    }

    /** Decodes base64url, with or without padding. */
    static byte[] base64Url(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '=') {
            end--;
        }
        return Base64.getUrlDecoder().decode(value.substring(0, end));
    }
}
