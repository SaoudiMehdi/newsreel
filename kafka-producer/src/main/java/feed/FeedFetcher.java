package feed;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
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

/**
 * Fetches feeds with conditional requests: the ETag / Last-Modified of the previous
 * response is sent back, so an unchanged feed costs a 304 with no body (ADR-0033).
 * Validators are kept in memory; after a restart the first poll is a full fetch.
 *
 * A feed is untrusted input: its body is capped ({@link #MAX_BYTES} by default, about 50
 * times a real feed) and the whole response, body included, must arrive within the timeout.
 * The request timeout alone only covers the wait for the headers, so a feed that trickled
 * its body could otherwise stall every poll, and a huge one exhaust the heap.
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

    public FeedFetcher(String userAgent, Duration timeout) {
        this(userAgent, timeout, MAX_BYTES);
    }

    FeedFetcher(String userAgent, Duration timeout, int maxBytes) {
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.userAgent = userAgent;
        this.timeout = timeout;
        this.maxBytes = maxBytes;
    }

    /**
     * @return the feed body, or empty if the feed hasn't changed since the last fetch (304)
     * @throws IOException on any other non-2xx status (e.g. a feed that now answers 403), a
     *         body over the size cap, or a response not complete within the timeout
     */
    public Optional<byte[]> fetch(String url) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("User-Agent", userAgent)
                .header("Accept", "application/rss+xml, application/atom+xml, application/xml;q=0.9, */*;q=0.1")
                .GET();
        Validators previous = validators.get(url);
        if (previous != null) {
            if (previous.etag() != null) request.header("If-None-Match", previous.etag());
            if (previous.lastModified() != null) request.header("If-Modified-Since", previous.lastModified());
        }
        HttpResponse<byte[]> response = send(request.build(), url);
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

    /** The response with its whole body, within {@link #timeout}, or an IOException. */
    private HttpResponse<byte[]> send(HttpRequest request, String url) throws IOException, InterruptedException {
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
