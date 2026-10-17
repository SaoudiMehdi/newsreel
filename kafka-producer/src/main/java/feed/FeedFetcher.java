package feed;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Fetches feeds with conditional requests: the ETag / Last-Modified of the previous
 * response is sent back, so an unchanged feed costs a 304 with no body (ADR-0033).
 * Validators are kept in memory; after a restart the first poll is a full fetch.
 *
 * A feed is untrusted input: its body is capped ({@link #MAX_BYTES} by default, about 50
 * times a real feed) and the whole response, body included, must arrive within the timeout.
 * The request timeout alone only covers the wait for the headers, so a feed that trickled
 * its body could otherwise stall every poll, and a huge one exhaust the heap.
 *
 * A feed is fetched only as its site allows (ADR-0077): the site's robots.txt is read at most
 * once a day and a disallowed feed isn't fetched, and redirects are followed only on the
 * feed's own site, never to another domain such as a toll or licensing gateway.
 */
public final class FeedFetcher {

    /** Largest feed body accepted. Real feeds are 20 to 100 KB. */
    public static final int MAX_BYTES = 5 * 1024 * 1024;

    private record Validators(String etag, String lastModified) {}

    private final HttpClient http;
    private final String userAgent;
    private final Duration timeout;
    private final int maxBytes;
    private final Map<String, Validators> validators = new ConcurrentHashMap<>();

    /** Redirects followed for one feed, all on the feed's own site. */
    static final int MAX_REDIRECTS = 3;
    /** How long a site's robots.txt is trusted before it's read again. */
    static final Duration ROBOTS_TTL = Duration.ofDays(1);
    private static final int MAX_ROBOTS_BYTES = 512 * 1024;

    private record Robots(RobotsTxt rules, Instant fetchedAt) {}

    private final Map<String, Robots> robots = new ConcurrentHashMap<>();
    private final String token;

    public FeedFetcher(String userAgent, Duration timeout) {
        this(userAgent, timeout, MAX_BYTES);
    }

    FeedFetcher(String userAgent, Duration timeout, int maxBytes) {
        // Redirects are followed by hand (ADR-0077): only on the feed's own site, so a feed
        // never lands on a paywall or a toll page on another domain.
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        this.userAgent = userAgent;
        this.timeout = timeout;
        this.maxBytes = maxBytes;
        // The product token robots.txt groups are matched against: "Newsreel" in "Newsreel/1.0 (...)"
        this.token = userAgent.split("[/\\s]", 2)[0];
    }

    /**
     * @return the feed body, or empty if the feed hasn't changed since the last fetch (304)
     * @throws IOException on any other non-2xx status (e.g. a feed that now answers 403), a
     *         body over the size cap, a response not complete within the timeout, a feed its
     *         site's robots.txt disallows, or a redirect to another site
     */
    public Optional<byte[]> fetch(String url) throws IOException, InterruptedException {
        URI target = URI.create(url);
        if (!robotsFor(target).allows(pathOf(target))) {
            throw new IOException("robots.txt of " + target.getHost() + " disallows " + pathOf(target));
        }
        Validators previous = validators.get(url);
        HttpResponse<byte[]> response = get(target, maxBytes, request -> {
            request.header("Accept", "application/rss+xml, application/atom+xml, application/xml;q=0.9, */*;q=0.1");
            if (previous != null) {
                if (previous.etag() != null) request.header("If-None-Match", previous.etag());
                if (previous.lastModified() != null) request.header("If-Modified-Since", previous.lastModified());
            }
        });
        if (response.statusCode() == 304) {
            return Optional.empty();
        }
        if (response.statusCode() / 100 != 2) {
            throw new IOException("HTTP " + response.statusCode() + " from " + url);
        }
        String etag = response.headers().firstValue("ETag").orElse(null);
        String lastModified = response.headers().firstValue("Last-Modified").orElse(null);
        if (etag != null || lastModified != null) {
            validators.put(url, new Validators(etag, lastModified));
        }
        return Optional.of(response.body());
    }

    /**
     * The site's robots.txt rules for this crawler, read at most once a day per site. No
     * robots.txt (a 4xx) allows everything; a robots.txt that can't be read (5xx, network)
     * keeps the last rules known, or disallows everything if there are none yet (RFC 9309
     * 2.3.1.4), and is retried at the next poll.
     */
    private RobotsTxt robotsFor(URI feed) throws InterruptedException {
        String site = feed.getScheme() + "://" + feed.getRawAuthority();
        Robots known = robots.get(site);
        if (known != null && known.fetchedAt().plus(ROBOTS_TTL).isAfter(Instant.now())) return known.rules();
        try {
            HttpResponse<byte[]> response = get(URI.create(site + "/robots.txt"), MAX_ROBOTS_BYTES, request -> {});
            RobotsTxt rules;
            if (response.statusCode() / 100 == 2) {
                rules = RobotsTxt.parse(new String(response.body(), StandardCharsets.UTF_8), token);
            } else if (response.statusCode() / 100 == 4) {
                rules = RobotsTxt.ALLOW_ALL;
            } else {
                return known != null ? known.rules() : RobotsTxt.DISALLOW_ALL;
            }
            robots.put(site, new Robots(rules, Instant.now()));
            return rules;
        } catch (IOException e) {
            return known != null ? known.rules() : RobotsTxt.DISALLOW_ALL;
        }
    }

    /**
     * GET {@code start}, following up to {@link #MAX_REDIRECTS} redirects on the same site.
     * A redirect to another site (a paywall, a toll page) is not followed: an IOException.
     */
    private HttpResponse<byte[]> get(URI start, int maxBytes, Consumer<HttpRequest.Builder> headers)
            throws IOException, InterruptedException {
        URI target = start;
        for (int redirects = 0; ; redirects++) {
            HttpRequest.Builder request = HttpRequest.newBuilder(target)
                    .timeout(timeout)
                    .header("User-Agent", userAgent)
                    .GET();
            headers.accept(request);
            HttpResponse<byte[]> response = send(request.build(), start.toString(), maxBytes);
            int status = response.statusCode();
            if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308) return response;
            String location = response.headers().firstValue("Location").orElse(null);
            if (location == null) throw new IOException("HTTP " + status + " without a Location from " + target);
            URI next = target.resolve(location);
            if (!sameSite(target, next)) {
                throw new IOException("redirect from " + target.getHost() + " to another site (" + next.getHost()
                        + "), not followed: " + start);
            }
            if (redirects == MAX_REDIRECTS) throw new IOException("too many redirects from " + start);
            target = next;
        }
    }

    /** The path robots.txt rules apply to: the path and its query. */
    private static String pathOf(URI uri) {
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        return uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
    }

    /** Same site: the same host, give or take "www.", and the same scheme or an upgrade to https. */
    static boolean sameSite(URI from, URI to) {
        if (to.getHost() == null || from.getHost() == null) return false;
        String a = from.getHost().toLowerCase(java.util.Locale.ROOT).replaceFirst("^www\\.", "");
        String b = to.getHost().toLowerCase(java.util.Locale.ROOT).replaceFirst("^www\\.", "");
        boolean scheme = to.getScheme().equalsIgnoreCase(from.getScheme()) || "https".equalsIgnoreCase(to.getScheme());
        return a.equals(b) && scheme;
    }

    /** The response with its whole body, within {@link #timeout}, or an IOException. */
    private HttpResponse<byte[]> send(HttpRequest request, String url, int maxBytes)
            throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<byte[]>> pending =
                http.sendAsync(request, info -> new CappedBody(maxBytes, url));
        try {
            return pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw new HttpTimeoutException("no complete response from " + url + " within " + timeout);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) throw io;
            throw new IOException("fetching " + url + " failed", cause);
        }
    }

    /** Collects the body, and fails as soon as it grows past the cap instead of buffering it. */
    private static final class CappedBody implements HttpResponse.BodySubscriber<byte[]> {

        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final int maxBytes;
        private final String url;
        private Flow.Subscription subscription;

        CappedBody(int maxBytes, String url) {
            this.maxBytes = maxBytes;
            this.url = url;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (body.isDone()) return;   // already failed: ignore what was in flight
            for (ByteBuffer buffer : buffers) {
                if ((long) out.size() + buffer.remaining() > maxBytes) {
                    subscription.cancel();
                    body.completeExceptionally(new IOException("feed " + url + " is larger than " + maxBytes + " bytes"));
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                out.writeBytes(chunk);
            }
        }

        @Override
        public void onError(Throwable error) {
            body.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            body.complete(out.toByteArray());
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }
    }
}
