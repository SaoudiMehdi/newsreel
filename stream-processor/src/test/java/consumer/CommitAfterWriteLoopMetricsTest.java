package consumer;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.common.TopicPartition;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** The loop's metrics (ADR-0045): what the alerts are built on. */
public class CommitAfterWriteLoopMetricsTest {

    private static final TopicPartition P0 = new TopicPartition("NewsTopic", 0);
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

    private double counter(String name, String... tags) {
        var c = registry.find(name).tags(tags).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    public void countsProcessedDeadLetteredAndTransientFailures() {
        LogBackedMockConsumer consumer = new LogBackedMockConsumer(P0);
        consumer.append(P0, "ok-1");
        consumer.append(P0, "poison");
        consumer.append(P0, "flaky");
        consumer.append(P0, "ok-2");
        AtomicInteger flakyLeft = new AtomicInteger(1);
        CommitAfterWriteLoop loop = new CommitAfterWriteLoop("metrics-test", consumer, record -> {
            if (record.value().equals("poison")) throw new IllegalArgumentException("malformed JSON");
            if (record.value().equals("flaky") && flakyLeft.getAndDecrement() > 0) throw new IllegalStateException("down");
        }, e -> e instanceof IllegalStateException, (app, record, cause) -> { }, Duration.ZERO, Duration.ZERO, Duration.ZERO);

        loop.pollOnce();
        loop.pollOnce();

        assertEquals(3, counter("pipeline.records.processed", "consumer", "metrics-test"), 0);
        assertEquals(1, counter("pipeline.records.dead.lettered", "consumer", "metrics-test"), 0);
        assertEquals(1, counter("pipeline.records.transient.failures", "consumer", "metrics-test"), 0);
        double last = registry.find("pipeline.records.last.processed.seconds").tags("consumer", "metrics-test").gauge().value();
        assertTrue("last success time is set to now", Math.abs(last - System.currentTimeMillis() / 1000.0) < 60);
    }
}
