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
import static org.junit.Assert.fail;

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
        server.createContext("/huge", exchange -> {   // 64 KB, over the 16 KB cap the tests use
            exchange.sendResponseHeaders(200, 0);   // chunked: no Content-Length to reject up front
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(new byte[64 * 1024]);
            } catch (IOException ignored) {
                // the client hung up once over the cap
            }
            exchange.close();
        });
        server.createContext("/trickle", exchange -> {   // headers at once, then a stalled body
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("<rss>".getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(3_000);
            } catch (IOException | InterruptedException ignored) {
                // the client gave up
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

    @Test
    public void aBodyOverTheCapIsRejected() throws Exception {
        try {
            new FeedFetcher("test", Duration.ofSeconds(5), 16 * 1024).fetch(url("/huge"));
            fail("a 64 KB body passed a 16 KB cap");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("larger than 16384 bytes"));
        }
    }

    @Test
    public void aBodyThatStallsTimesOutWithinTheDeadline() throws Exception {
        long start = System.nanoTime();
        try {
            new FeedFetcher("test", Duration.ofSeconds(1)).fetch(url("/trickle"));
            fail("a stalled body was waited for");
        } catch (java.net.http.HttpTimeoutException e) {
            long ms = (System.nanoTime() - start) / 1_000_000;
            assertTrue("gave up after " + ms + " ms", ms < 2_500);
        }
    }

    @Test(expected = IOException.class)
    public void blockedFeedIsAnError() throws Exception {
        new FeedFetcher("test", Duration.ofSeconds(5)).fetch(url("/blocked"));
    }
}
