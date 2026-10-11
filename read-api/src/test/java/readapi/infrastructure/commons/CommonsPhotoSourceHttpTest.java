package readapi.infrastructure.commons;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import readapi.domain.port.PhotoSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR-0067: the adapter against a real (local) HTTP server that misbehaves: every request
 * ends within the deadline, and its concurrency slot is always given back.
 */
class CommonsPhotoSourceHttpTest {

    private static final Duration DEADLINE = Duration.ofMillis(700);

    /** What the server answers on /api, chosen by each test. */
    private volatile Handler answer;

    interface Handler {
        void handle(HttpExchange exchange) throws IOException, InterruptedException;
    }

    private HttpServer server;
    private CommonsPhotoSource source;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/api", exchange -> {
            try {
                answer.handle(exchange);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // the client gave up: expected in the stall tests
            } finally {
                exchange.close();
            }
        });
        server.start();
        URI api = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api");
        source = new CommonsPhotoSource(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build(), api, 400, DEADLINE);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static void send(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    /** Headers and a few bytes, then nothing for far longer than the deadline. */
    private static void stall(HttpExchange exchange) throws IOException, InterruptedException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, 1000);
        OutputStream out = exchange.getResponseBody();
        out.write("{\"query\":".getBytes(StandardCharsets.UTF_8));
        out.flush();
        Thread.sleep(10_000);
    }

    private static final String ANSWER = """
            {"query":{"pages":[{"ns":6,"title":"File:A.jpg","imageinfo":[{
              "thumburl":"https://thumb.wikimedia.org/a/500px-A.jpg",
              "descriptionurl":"https://commons.wikimedia.org/wiki/File:A.jpg",
              "extmetadata":{"LicenseShortName":{"value":"CC0"}},
              "mime":"image/jpeg"}]}]}}""";

    @Test
    void aNormalAnswerIsRead() {
        answer = e -> send(e, 200, "application/json; charset=utf-8", ANSWER.getBytes(StandardCharsets.UTF_8));
        assertEquals("CC0", source.lookup("A.jpg").orElseThrow().credit().licence());
    }

    @Test
    void aBodyThatStallsAfterItsHeadersEndsAtTheDeadline() {
        answer = CommonsPhotoSourceHttpTest::stall;
        long start = System.nanoTime();
        PhotoSource.UnavailableException e = assertThrows(PhotoSource.UnavailableException.class, () -> source.lookup("A.jpg"));
        long millis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(millis < DEADLINE.toMillis() + 1500, "ended after " + millis + " ms, not the server's 10 s");
        assertTrue(e.getMessage().contains("within"), e.getMessage());
    }

    @Test
    void stalledRequestsAlwaysGiveTheirSlotBack() throws Exception {
        // Twice as many stalls as slots, at once: each ends at the deadline (or waits for a
        // slot, then ends), and none keeps its slot.
        answer = CommonsPhotoSourceHttpTest::stall;
        ExecutorService pool = Executors.newFixedThreadPool(CommonsPhotoSource.MAX_CONCURRENT * 2);
        List<Future<?>> calls = new ArrayList<>();
        for (int i = 0; i < CommonsPhotoSource.MAX_CONCURRENT * 2; i++) {
            calls.add(pool.submit(() -> assertThrows(PhotoSource.UnavailableException.class, () -> source.lookup("A.jpg"))));
        }
        for (Future<?> call : calls) call.get();
        pool.shutdownNow();

        answer = e -> send(e, 200, "application/json", ANSWER.getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < CommonsPhotoSource.MAX_CONCURRENT + 1; i++) {
            assertTrue(source.lookup("A.jpg").isPresent(), "every slot is free again");
        }
    }

    @Test
    void aBodyOverTheCapIsRefused() {
        byte[] big = new byte[CommonsPhotoSource.MAX_BYTES + 1];
        answer = e -> send(e, 200, "application/json", big);
        PhotoSource.UnavailableException e = assertThrows(PhotoSource.UnavailableException.class, () -> source.lookup("A.jpg"));
        assertTrue(e.getMessage().contains("Larger than"), e.getMessage());
    }

    @Test
    void anErrorStatusIsUnavailable() {
        answer = e -> send(e, 503, "text/html", "<h1>busy</h1>".getBytes(StandardCharsets.UTF_8));
        PhotoSource.UnavailableException e = assertThrows(PhotoSource.UnavailableException.class, () -> source.lookup("A.jpg"));
        assertTrue(e.getMessage().contains("503"), e.getMessage());
    }

    @Test
    void theMediaTypeIsReadWithoutItsParameters() {
        answer = e -> send(e, 200, "Image/PNG; charset=binary", new byte[] {1, 2, 3});
        URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/x");
        assertEquals("image/png 3", source.fetch(uri, (status, type, body) -> type + " " + body.length));
    }
}
