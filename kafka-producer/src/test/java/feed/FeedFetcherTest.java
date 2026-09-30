package feed;

import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Against a local HTTP server: no network, no external feed. */
public class FeedFetcherTest {

    private static final byte[] BODY = "<rss/>".getBytes(StandardCharsets.UTF_8);

    private HttpServer server;
    private final List<String> ifNoneMatch = new ArrayList<>();

    @Before
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/feed", exchange -> {
            String sent = exchange.getRequestHeaders().getFirst("If-None-Match");
            ifNoneMatch.add(sent);
            if ("\"v1\"".equals(sent)) {
                exchange.sendResponseHeaders(304, -1);
            } else {
                exchange.getResponseHeaders().add("ETag", "\"v1\"");
                exchange.sendResponseHeaders(200, BODY.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(BODY);
                }
            }
            exchange.close();
        });
        server.createContext("/blocked", exchange -> {
            exchange.sendResponseHeaders(403, -1);
            exchange.close();
        });
        server.start();
    }

    @After
    public void stop() {
        server.stop(0);
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    @Test
    public void secondFetchIsConditionalAndReturnsNothingWhenUnchanged() throws Exception {
        FeedFetcher fetcher = new FeedFetcher("test", Duration.ofSeconds(5));

        Optional<byte[]> first = fetcher.fetch(url("/feed"));
        Optional<byte[]> second = fetcher.fetch(url("/feed"));

        assertArrayEquals(BODY, first.orElseThrow());
        assertTrue("304 Not Modified means nothing to parse", second.isEmpty());
        assertEquals(List.of("null", "\"v1\""), ifNoneMatch.stream().map(String::valueOf).toList());
    }

    @Test(expected = IOException.class)
    public void blockedFeedIsAnError() throws Exception {
        new FeedFetcher("test", Duration.ofSeconds(5)).fetch(url("/blocked"));
    }
}
