package io.vertesia.webhooks;

/**
 * The STS key set could not be fetched or parsed. Answer the webhook with a 5xx status, so that
 * Vertesia retries the delivery.
 */
public class WebhookJwksException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public WebhookJwksException(String message) {
        super(message);
    }

    public WebhookJwksException(String message, Throwable cause) {
        super(message, cause);
    }
}
