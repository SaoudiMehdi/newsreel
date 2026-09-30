package feed;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fetches feeds with conditional requests: the ETag / Last-Modified of the previous
 * response is sent back, so an unchanged feed costs a 304 with no body (ADR-0033).
 * Validators are kept in memory; after a restart the first poll is a full fetch.
 */
public final class FeedFetcher {

    private record Validators(String etag, String lastModified) {}

    private final HttpClient http;
    private final String userAgent;
    private final Duration timeout;
    private final Map<String, Validators> validators = new ConcurrentHashMap<>();

    public FeedFetcher(String userAgent, Duration timeout) {
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.userAgent = userAgent;
        this.timeout = timeout;
    }

    /**
     * @return the feed body, or empty if the feed hasn't changed since the last fetch (304)
     * @throws IOException on any other non-2xx status, e.g. a feed that now answers 403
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
        HttpResponse<byte[]> response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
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
}
