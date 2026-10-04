package index;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/** Minimal SPARQL-over-HTTP client (POST, JSON results). */
public final class SparqlClient {

    private final HttpClient http;
    private final URI endpoint;
    private final String userAgent;
    private final Duration timeout;

    public SparqlClient(URI endpoint, String userAgent, Duration timeout) {
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.endpoint = endpoint;
        this.userAgent = userAgent;
        this.timeout = timeout;
    }

    /** @return the response body; throws on any non-200 status */
    public String select(String query) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(request(query), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw error(response.statusCode(), response.body());
        }
        return response.body();
    }

    /**
     * Like {@link #select}, but returns the body as a stream to read incrementally, for
     * results too large to hold as one string (the actor index). The caller closes it.
     * The timeout covers the wait for the response to start, not reading the body.
     */
    public InputStream selectStream(String query) throws IOException, InterruptedException {
        HttpResponse<InputStream> response = http.send(request(query), HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            try (InputStream body = response.body()) {
                throw error(response.statusCode(), new String(body.readNBytes(300), StandardCharsets.UTF_8));
            }
        }
        return response.body();
    }

    private HttpRequest request(String query) {
        return HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                // Wikidata-family services require a descriptive User-Agent.
                .header("User-Agent", userAgent)
                .header("Accept", "application/sparql-results+json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("query=" + URLEncoder.encode(query, StandardCharsets.UTF_8)))
                .build();
    }

    private IOException error(int status, String body) {
        return new IOException("SPARQL endpoint " + endpoint + " returned HTTP " + status
                + ": " + body.substring(0, Math.min(300, body.length())));
    }
}
