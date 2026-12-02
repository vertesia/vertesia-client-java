package io.vertesia.webhooks;

/**
 * Provides the key set a {@link WebhookVerifier} checks signatures with: usually a {@link
 * WebhookJwksProvider}, or a fixed {@link WebhookJwks} in tests.
 */
@FunctionalInterface
public interface WebhookKeySource {
    /**
     * Returns the key set.
     *
     * @param refresh true when a request named a key the last key set did not have: fetch the key
     *     set again if the source can
     * @throws WebhookJwksException when the key set cannot be obtained
     */
    WebhookJwks keys(boolean refresh);
}
