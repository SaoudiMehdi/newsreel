package readapi.domain.service;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-0067: one build at a time, the previous value meanwhile and after a failed rebuild. */
class SingleFlightCacheTest {

    private static final Instant T0 = Instant.parse("2026-10-11T12:00:00Z");
    private final SingleFlightCache<String, String> cache = new SingleFlightCache<>(Duration.ofMinutes(10));

    @Test
    void aValueIsKeptUntilItExpires() {
        AtomicInteger builds = new AtomicInteger();
        assertEquals("v1", cache.get("k", T0, () -> "v" + builds.incrementAndGet()));
        assertEquals("v1", cache.get("k", T0.plusSeconds(599), () -> "v" + builds.incrementAndGet()));
        assertEquals("v2", cache.get("k", T0.plusSeconds(600), () -> "v" + builds.incrementAndGet()));
    }

    @Test
    void othersGetThePreviousValueWhileOneRebuilds() throws Exception {
        cache.get("k", T0, () -> "old");
        CountDownLatch building = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<String> rebuild = pool.submit(() -> cache.get("k", T0.plusSeconds(700), () -> {
            building.countDown();
            await(release);
            return "new";
        }));
        assertTrue(building.await(5, TimeUnit.SECONDS));
        assertEquals("old", cache.get("k", T0.plusSeconds(701), () -> "a second build"), "not built twice");
        release.countDown();
        assertEquals("new", rebuild.get());
        assertEquals("new", cache.get("k", T0.plusSeconds(702), () -> "unused"));
        pool.shutdown();
    }

    @Test
    void theFirstBuildIsWaitedFor() throws Exception {
        CountDownLatch building = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<String> first = pool.submit(() -> cache.get("k", T0, () -> {
            building.countDown();
            await(release);
            return "v";
        }));
        assertTrue(building.await(5, TimeUnit.SECONDS));
        Future<String> second = pool.submit(() -> cache.get("k", T0, () -> "a second build"));
        Thread.sleep(100);
        assertTrue(!second.isDone(), "waits: there's nothing older to serve");
        release.countDown();
        assertEquals("v", first.get());
        assertEquals("v", second.get());
        pool.shutdown();
    }

    @Test
    void aFailedRebuildKeepsThePreviousValue() {
        cache.get("k", T0, () -> "old");
        assertEquals("old", cache.get("k", T0.plusSeconds(700), () -> { throw new IllegalStateException("Cassandra down"); }));
        assertEquals("new", cache.get("k", T0.plusSeconds(701), () -> "new"), "tried again on the next call");
    }

    @Test
    void anErrorInTheFirstBuildReleasesItsWaiters() throws Exception {
        // ADR-0069: an Error (e.g. OutOfMemoryError) used to leave waiters blocked forever.
        CountDownLatch building = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<String> first = pool.submit(() -> cache.get("k", T0, () -> {
            building.countDown();
            await(release);
            throw new StackOverflowError("simulated");
        }));
        assertTrue(building.await(5, TimeUnit.SECONDS));
        Future<String> waiter = pool.submit(() -> cache.get("k", T0, () -> "a second build"));
        Thread.sleep(100);
        release.countDown();
        java.util.concurrent.ExecutionException e = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> waiter.get(5, TimeUnit.SECONDS), "released, not left waiting");
        assertTrue(e.getCause() instanceof StackOverflowError, String.valueOf(e.getCause()));
        assertThrows(java.util.concurrent.ExecutionException.class, () -> first.get(5, TimeUnit.SECONDS));
        assertEquals("v", cache.get("k", T0, () -> "v"), "the next call builds again");
        pool.shutdownNow();
    }

    @Test
    void aFailedFirstBuildFails() {
        assertThrows(IllegalStateException.class, () -> cache.get("k", T0, () -> { throw new IllegalStateException("down"); }));
        assertEquals("v", cache.get("k", T0, () -> "v"), "and the next call builds again");
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
