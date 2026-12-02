package io.vertesia.webhooks;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import okhttp3.CacheControl;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;

/**
 * Fetches the STS key set and caches it.
 *
 * <p>It fetches the key set again when the cache expires, and when a request names a key it does not
 * know (the STS rotates its keys), at most once per minimum refresh interval, failed attempts
 * included, so that neither requests naming unknown keys nor an unreachable STS can make it fetch on
 * every request. When a scheduled fetch fails, it keeps serving the key set it has for up to the
 * maximum staleness after its last successful fetch. Reading a cached key set never waits for a fetch
 * in progress. The built-in fetch reads the key set over HTTPS only, or plain HTTP to a loopback
 * address. It is thread-safe.
 */
public final class WebhookJwksProvider implements WebhookKeySource {
    public static final Duration DEFAULT_CACHE_TTL = Duration.ofHours(1);
    public static final Duration DEFAULT_MIN_REFRESH_INTERVAL = Duration.ofSeconds(30);

    /** How long after its last successful fetch a key set is still used while new fetches fail. */
    public static final Duration DEFAULT_MAX_STALE = Duration.ofHours(24);

    private static final long MAX_JWKS_BYTES = 1 << 20;

    /** Returns the JSON of a key set. */
    @FunctionalInterface
    public interface Fetcher {
        String fetch() throws IOException;
    }

    /** The cache, replaced as a whole so that readers never lock. */
    private record State(
            WebhookJwks jwks, Instant fetchedAt, Instant attemptedAt, WebhookJwksException error) {
        static final State EMPTY = new State(null, null, null, null);
    }

    private final Fetcher fetcher;
    private final Duration cacheTtl;
    private final Duration minRefreshInterval;
    private final Duration maxStale;
    private final Clock clock;
    private final ReentrantLock fetchLock = new ReentrantLock();
    private volatile State state = State.EMPTY;

    private WebhookJwksProvider(Builder builder, Fetcher fetcher) {
        this.fetcher = fetcher;
        this.cacheTtl = builder.cacheTtl;
        this.minRefreshInterval = builder.minRefreshInterval;
        this.maxStale =
                builder.maxStale.compareTo(builder.cacheTtl) < 0
                        ? builder.cacheTtl
                        : builder.maxStale;
        this.clock = builder.clock;
    }

    /** A provider of the key set of an STS, such as {@code https://sts.us1.vertesia.io}. */
    public static WebhookJwksProvider forSts(String stsUrl) {
        return builder().stsUrl(stsUrl).build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * {@inheritDoc}
     *
     * <p>A refresh within the minimum refresh interval of the last attempt does not fetch: it returns
     * the key set, or throws the error of that attempt when it failed.
     */
    @Override
    public WebhookJwks keys(boolean refresh) {
        WebhookJwks cached = cached(state, refresh);
        if (cached != null) {
            return cached;
        }
        if (!fetchLock.tryLock()) {
            if (!refresh) {
                // While another caller fetches, serve the expired key set rather than wait.
                WebhookJwks stale = usable(state);
                if (stale != null) {
                    return stale;
                }
            }
            fetchLock.lock();
        }
        try {
            // Another caller may have fetched while this one waited.
            State current = state;
            cached = cached(current, refresh);
            if (cached != null) {
                return cached;
            }
            Instant now = clock.instant();
            if (current.attemptedAt != null
                    && Duration.between(current.attemptedAt, now).compareTo(minRefreshInterval)
                            < 0) {
                if (refresh && current.error != null) {
                    throw current.error;
                }
                if (refresh && current.jwks != null) {
                    return current.jwks;
                }
                return usableOrThrow(current);
            }
            try {
                WebhookJwks jwks = load();
                state = new State(jwks, clock.instant(), now, null);
                return jwks;
            } catch (WebhookJwksException e) {
                State failed = new State(current.jwks, current.fetchedAt, now, e);
                state = failed;
                WebhookJwks stale = refresh ? null : usable(failed);
                if (stale == null) {
                    throw e;
                }
                return stale;
            }
        } finally {
            fetchLock.unlock();
        }
    }

    /**
     * The key set when it can be used without fetching: younger than the cache TTL, or, for a
     * refresh, than the minimum refresh interval.
     */
    private WebhookJwks cached(State current, boolean refresh) {
        if (current.jwks == null) {
            return null;
        }
        Duration age = Duration.between(current.fetchedAt, clock.instant());
        return age.compareTo(refresh ? minRefreshInterval : cacheTtl) < 0 ? current.jwks : null;
    }

    private WebhookJwks usable(State current) {
        if (current.jwks == null) {
            return null;
        }
        Duration age = Duration.between(current.fetchedAt, clock.instant());
        return age.compareTo(maxStale) < 0 ? current.jwks : null;
    }

    private WebhookJwks usableOrThrow(State current) {
        WebhookJwks jwks = usable(current);
        if (jwks != null) {
            return jwks;
        }
        throw current.error != null ? current.error : new WebhookJwksException("No JWKS available");
    }

    private WebhookJwks load() {
        String json;
        try {
            json = fetcher.fetch();
        } catch (IOException | RuntimeException e) {
            if (e instanceof WebhookJwksException jwksException) {
                throw jwksException;
            }
            throw new WebhookJwksException("Could not fetch the JWKS: " + e.getMessage(), e);
        }
        return WebhookJwks.parse(json);
    }

    /**
     * Whether a key set may be read from the URL: over HTTPS, or plain HTTP to a loopback address
     * for local tests.
     */
    static boolean trustedUrl(HttpUrl url) {
        if (url.isHttps()) {
            return true;
        }
        String host = url.host();
        if (host.equals("localhost")) {
            return true;
        }
        // Only an IP literal: never resolve a name to decide.
        if (!host.matches("[0-9.]+") && !host.contains(":")) {
            return false;
        }
        try {
            return InetAddress.getByName(host).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    public static final class Builder {
        private Fetcher fetcher;
        private Duration cacheTtl = DEFAULT_CACHE_TTL;
        private Duration minRefreshInterval = DEFAULT_MIN_REFRESH_INTERVAL;
        private Duration maxStale = DEFAULT_MAX_STALE;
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

        /**
         * The HTTP client that fetches the key set; defaults to one with a 10-second timeout. Whatever
         * the client, the key set is only read over HTTPS, or plain HTTP to a loopback address, and
         * never from its cache.
         */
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

        /**
         * How long after its last successful fetch a key set is still used while new fetches fail;
         * never less than the cache TTL.
         */
        public Builder maxStale(Duration maxStale) {
            this.maxStale = Objects.requireNonNull(maxStale);
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        /**
         * @throws IllegalArgumentException when the key set URL is not HTTPS, or plain HTTP to a
         *     loopback address
         */
        public WebhookJwksProvider build() {
            Fetcher built = fetcher;
            if (built == null) {
                if (jwksUrl == null) {
                    throw new IllegalStateException("Set stsUrl, jwksUrl or fetcher");
                }
                HttpUrl url = HttpUrl.get(jwksUrl);
                if (!trustedUrl(url)) {
                    throw new IllegalArgumentException("The JWKS URL must use HTTPS: " + jwksUrl);
                }
                OkHttpClient client =
                        httpClient != null
                                ? httpClient
                                : new OkHttpClient.Builder()
                                        .callTimeout(Duration.ofSeconds(10))
                                        .followSslRedirects(false)
                                        .build();
                built = httpFetcher(client, url);
            }
            return new WebhookJwksProvider(this, built);
        }

        private static Fetcher httpFetcher(OkHttpClient client, HttpUrl url) {
            Request request =
                    new Request.Builder()
                            .url(url)
                            .header("Accept", "application/json")
                            // A refresh is for a key the last key set did not have: never a cached
                            // copy.
                            .cacheControl(CacheControl.FORCE_NETWORK)
                            .build();
            return () -> {
                try (Response response = client.newCall(request).execute()) {
                    // A redirect must not downgrade the key set to an unauthenticated connection.
                    HttpUrl finalUrl = response.request().url();
                    if (!trustedUrl(finalUrl)) {
                        throw new WebhookJwksException(
                                "The JWKS was redirected to a URL that does not use HTTPS: "
                                        + finalUrl.redact());
                    }
                    if (response.code() != 200) {
                        throw new WebhookJwksException(
                                "Could not fetch the JWKS: HTTP " + response.code());
                    }
                    return readBounded(response.body());
                }
            };
        }

        /** Reads the body, refusing more than the limit whatever its announced length. */
        private static String readBounded(ResponseBody body) throws IOException {
            BufferedSource source = body.source();
            Buffer buffer = new Buffer();
            while (buffer.size() <= MAX_JWKS_BYTES) {
                if (source.read(buffer, 8192) == -1) {
                    return buffer.readString(StandardCharsets.UTF_8);
                }
            }
            throw new WebhookJwksException("The JWKS is too large");
        }
    }
}
