import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** The daily refresh's outcome metrics (ADR-0045): success, retry, gave_up, and the last success time. */
public class IndexSchedulerMetricsTest {

    private SimpleMeterRegistry registry;

    @Before
    public void attach() {
        registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);
    }

    @After
    public void detach() {
        Metrics.removeRegistry(registry);
    }

    private double outcome(String outcome) {
        var c = registry.find(IndexScheduler.REFRESHES).tags("outcome", outcome).counter();
        return c == null ? 0 : c.count();
    }

    private static IndexScheduler scheduler(java.util.concurrent.Callable<?> task) {
        return new IndexScheduler(task, Clock.fixed(Instant.parse("2026-10-05T01:00:00Z"), ZoneOffset.UTC),
                d -> false, LocalTime.of(4, 0), Duration.ZERO, 2);
    }

    @Test
    public void aRetriedSuccessCountsTheRetryAndTheSuccess() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        scheduler(() -> {
            if (calls.incrementAndGet() == 1) throw new java.io.IOException("QLever unreachable");
            return "ok";
        }).runWithRetries();

        assertEquals(1, outcome("retry"), 0);
        assertEquals(1, outcome("success"), 0);
        assertEquals(0, outcome("gave_up"), 0);
        double last = registry.find("pipeline.index.last.success.seconds").gauge().value();
        assertTrue("last success time is set", last > 0);
    }

    @Test
    public void givingUpIsCountedOnce() throws Exception {
        scheduler(() -> { throw new java.io.IOException("down"); }).runWithRetries();

        assertEquals("2 retries before giving up", 2, outcome("retry"), 0);
        assertEquals(1, outcome("gave_up"), 0);
        assertEquals(0, outcome("success"), 0);
    }
}
