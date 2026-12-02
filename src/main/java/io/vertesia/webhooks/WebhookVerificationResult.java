package io.vertesia.webhooks;

import java.util.Objects;

/**
 * The outcome of a webhook signature verification.
 *
 * <p>When {@code valid} is false, only {@code reason} is set. An HMAC verification sets {@code
 * deliveryId} and {@code timestamp} only, since the HMAC scheme signs no account or project.
 *
 * @param valid whether the request verified
 * @param reason why it did not, or null
 * @param deliveryId the signed delivery id, stable across retries: deduplicate on it
 * @param accountId the signed account id
 * @param projectId the signed project id
 * @param keyId the {@code kid} of the STS key that signed
 * @param timestamp the signed Unix time in seconds, or null
 */
public record WebhookVerificationResult(
        boolean valid,
        Reason reason,
        String deliveryId,
        String accountId,
        String projectId,
        String keyId,
        Long timestamp) {

    /** Why a request did not verify. */
    public enum Reason {
        MISSING_HEADER("missing_header"),
        UNSUPPORTED_VERSION("unsupported_version"),
        INVALID_TIMESTAMP("invalid_timestamp"),
        TIMESTAMP_OUT_OF_TOLERANCE("timestamp_out_of_tolerance"),
        UNKNOWN_KEY("unknown_key"),
        PROJECT_MISMATCH("project_mismatch"),
        ACCOUNT_MISMATCH("account_mismatch"),
        INVALID_SIGNATURE("invalid_signature");

        private final String code;

        Reason(String code) {
            this.code = code;
        }

        /** The reason as the other Vertesia SDKs name it, such as {@code invalid_signature}. */
        public String code() {
            return code;
        }

        /** The reason with the given {@link #code()}. */
        public static Reason fromCode(String code) {
            for (Reason reason : values()) {
                if (reason.code.equals(code)) {
                    return reason;
                }
            }
            throw new IllegalArgumentException("Unknown reason: " + code);
        }
    }

    static WebhookVerificationResult invalid(Reason reason) {
        return new WebhookVerificationResult(
                false, Objects.requireNonNull(reason), null, null, null, null, null);
    }

    static WebhookVerificationResult verified(
            String deliveryId, String accountId, String projectId, String keyId, long timestamp) {
        return new WebhookVerificationResult(
                true, null, deliveryId, accountId, projectId, keyId, timestamp);
    }
}
