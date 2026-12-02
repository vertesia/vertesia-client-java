package io.vertesia.webhooks;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Fetches the STS key set and caches it.
 *
 * <p>It fetches the key set again when the cache expires, and when a request names a key it does not
 * know (the STS rotates its keys), at most once per minimum refresh interval so that requests naming
 * unknown keys cannot make it fetch on every request. When a scheduled fetch fails, it keeps serving
 * the key set it has. It is thread-safe.
 */
public final class WebhookJwksProvider implements WebhookKeySource {
    public static final Duration DEFAULT_CACHE_TTL = Duration.ofHours(1);
    public static final Duration DEFAULT_MIN_REFRESH_INTERVAL = Duration.ofSeconds(30);
    private static final long MAX_JWKS_BYTES = 1 << 20;

    /** Returns the JSON of a key set. */
    @FunctionalInterface
    public interface Fetcher {
        String fetch() throws IOException;
    }

    private final Fetcher fetcher;
    private final Duration cacheTtl;
    private final Duration minRefreshInterval;
    private final Clock clock;

    private WebhookJwks jwks;
    private Instant fetchedAt;

    private WebhookJwksProvider(Builder builder) {
        this.fetcher = Objects.requireNonNull(builder.fetcher, "fetcher");
        this.cacheTtl = builder.cacheTtl;
        this.minRefreshInterval = builder.minRefreshInterval;
        this.clock = builder.clock;
    }

    /** A provider of the key set of an STS, such as {@code https://sts.us1.vertesia.io}. */
    public static WebhookJwksProvider forSts(String stsUrl) {
        return builder().stsUrl(stsUrl).build();
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public synchronized WebhookJwks keys(boolean refresh) {
        Instant now = clock.instant();
        if (jwks != null) {
            Duration age = Duration.between(fetchedAt, now);
            if (age.compareTo(refresh ? minRefreshInterval : cacheTtl) < 0) {
                return jwks;
            }
        }
        try {
            return load(now);
        } catch (WebhookJwksException e) {
            if (!refresh && jwks != null) {
                return jwks;
            }
            throw e;
        }
    }

    private WebhookJwks load(Instant now) {
        String json;
        try {
            json = fetcher.fetch();
        } catch (IOException | RuntimeException e) {
            if (e instanceof WebhookJwksException jwksException) {
                throw jwksException;
            }
            throw new WebhookJwksException("Could not fetch the JWKS: " + e.getMessage(), e);
        }
        jwks = WebhookJwks.parse(json);
        fetchedAt = now;
        return jwks;
    }

    public static final class Builder {
        private Fetcher fetcher;
        private Duration cacheTtl = DEFAULT_CACHE_TTL;
        private Duration minRefreshInterval = DEFAULT_MIN_REFRESH_INTERVAL;
        private Clock clock = Clock.systemUTC();
        private OkHttpClient httpClient;
        private String jwksUrl;

        private Builder() {}

        /** The STS of the region, such as {@code https://sts.us1.vertesia.io}. */
        public Builder stsUrl(String stsUrl) {
            String base = stsUrl.endsWith("/") ? stsUrl.substring(0, stsUrl.length() - 1) : stsUrl;
            return jwksUrl(base + "/.well-known/jwks.json");
        }

        /** The full URL of the key set. */
        public Builder jwksUrl(String jwksUrl) {
            this.jwksUrl = Objects.requireNonNull(jwksUrl);
            return this;
        }

        /** The HTTP client that fetches the key set; defaults to one with a 10-second timeout. */
        public Builder httpClient(OkHttpClient httpClient) {
            this.httpClient = Objects.requireNonNull(httpClient);
            return this;
        }

        /** Replaces the HTTP fetch, for tests or a custom transport. */
        public Builder fetcher(Fetcher fetcher) {
            this.fetcher = Objects.requireNonNull(fetcher);
            return this;
        }

        public Builder cacheTtl(Duration cacheTtl) {
            this.cacheTtl = Objects.requireNonNull(cacheTtl);
            return this;
        }

        public Builder minRefreshInterval(Duration minRefreshInterval) {
            this.minRefreshInterval = Objects.requireNonNull(minRefreshInterval);
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        public WebhookJwksProvider build() {
            if (fetcher == null) {
                if (jwksUrl == null) {
                    throw new IllegalStateException("Set stsUrl, jwksUrl or fetcher");
                }
                OkHttpClient client =
                        httpClient != null
                                ? httpClient
                                : new OkHttpClient.Builder()
                                        .callTimeout(Duration.ofSeconds(10))
                                        .build();
                fetcher = httpFetcher(client, jwksUrl);
            }
            return new WebhookJwksProvider(this);
        }

        private static Fetcher httpFetcher(OkHttpClient client, String url) {
            Request request =
                    new Request.Builder().url(url).header("Accept", "application/json").build();
            return () -> {
                try (Response response = client.newCall(request).execute()) {
                    if (response.code() != 200) {
                        throw new WebhookJwksException(
                                "Could not fetch the JWKS: HTTP " + response.code());
                    }
                    ResponseBody body = response.body();
                    if (body.contentLength() > MAX_JWKS_BYTES) {
                        throw new WebhookJwksException("The JWKS is too large");
                    }
                    return body.string();
                }
            };
        }
    }
}
