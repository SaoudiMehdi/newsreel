package index;

import java.io.IOException;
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
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                // Wikidata-family services require a descriptive User-Agent.
                .header("User-Agent", userAgent)
                .header("Accept", "application/sparql-results+json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("query=" + URLEncoder.encode(query, StandardCharsets.UTF_8)))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            String body = response.body();
            throw new IOException("SPARQL endpoint " + endpoint + " returned HTTP " + response.statusCode()
                    + ": " + body.substring(0, Math.min(300, body.length())));
        }
        return response.body();
    }
}
