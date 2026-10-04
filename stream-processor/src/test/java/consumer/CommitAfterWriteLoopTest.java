package consumer;

import org.apache.kafka.common.TopicPartition;
import org.junit.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class CommitAfterWriteLoopTest {

    private static final TopicPartition P0 = new TopicPartition("NewsTopic", 0);
    private static final TopicPartition P1 = new TopicPartition("NewsTopic", 1);

    /** Stands in for a Cassandra DriverException. */
    private static final class Unavailable extends RuntimeException {
        Unavailable() { super("cassandra unavailable"); }
    }

    private final List<String> handled = new ArrayList<>();
    /** Dead letters received, as "value: exception message". */
    private final List<String> deadLettered = new ArrayList<>();
    /** How many more times storing a dead letter fails. */
    private int deadLetterFailuresLeft;
    private final Map<String, Integer> failuresLeft = new HashMap<>();

    private CommitAfterWriteLoop loop(LogBackedMockConsumer consumer, Duration backoff) {
        return new CommitAfterWriteLoop("test", consumer, record -> {
            handled.add(record.value());
            if (record.value().startsWith("poison")) {
                throw new IllegalArgumentException("malformed JSON");
            }
            int left = failuresLeft.getOrDefault(record.value(), 0);
            if (left > 0) {
                failuresLeft.put(record.value(), left - 1);
                throw new Unavailable();
            }
        }, e -> e instanceof Unavailable, (app, record, cause) -> {
            if (deadLetterFailuresLeft > 0) {
                deadLetterFailuresLeft--;
                throw new IllegalStateException("DeadLetterTopic unavailable");
            }
            deadLettered.add(record.value() + ": " + cause.getMessage());
        }, Duration.ZERO, backoff, backoff);
    }

    @Test
    public void transientFailureDoesNotLetLaterRecordsCommitPastIt() {
        LogBackedMockConsumer consumer = new LogBackedMockConsumer(P0);
        consumer.append(P0, "a");
        consumer.append(P0, "b");
        consumer.append(P0, "c");
        failuresLeft.put("b", 1);
        CommitAfterWriteLoop loop = loop(consumer, Duration.ZERO);

        loop.pollOnce();

        // Before the fix, "c" succeeded and committed offset 3, silently dropping "b".
        assertEquals(List.of("a", "b"), handled);
        assertEquals(Long.valueOf(1), consumer.committedOffset(P0));

        loop.pollOnce();

        assertEquals(List.of("a", "b", "b", "c"), handled);
        assertEquals(Long.valueOf(3), consumer.committedOffset(P0));
    }

    @Test
    public void outageIsRetriedUntilItRecovers() {
        LogBackedMockConsumer consumer = new LogBackedMockConsumer(P0);
        consumer.append(P0, "a");
        consumer.append(P0, "b");
        failuresLeft.put("a", 3);
        CommitAfterWriteLoop loop = loop(consumer, Duration.ZERO);

        for (int i = 0; i < 4; i++) {
            assertNull("nothing may be committed during the outage", consumer.committedOffset(P0));
            loop.pollOnce();
        }

        assertEquals(List.of("a", "a", "a", "a", "b"), handled);
        assertEquals(Long.valueOf(2), consumer.committedOffset(P0));
    }

    @Test
    public void undecodableRecordIsSkippedAndCommittedPast() {
        LogBackedMockConsumer consumer = new LogBackedMockConsumer(P0);
        consumer.append(P0, "a");
        consumer.append(P0, "poison");
        consumer.append(P0, "c");
        CommitAfterWriteLoop loop = loop(consumer, Duration.ZERO);

        loop.pollOnce();

        assertEquals(List.of("a", "poison", "c"), handled);
        assertEquals(Long.valueOf(3), consumer.committedOffset(P0));
        assertTrue(consumer.paused().isEmpty());
        assertEquals("sent to the dead letters before being committed past", List.of("poison: malformed JSON"), deadLettered);
    }

    @Test
    public void aDeadLetterThatCantBeStoredIsRetriedNotDropped() {
        LogBackedMockConsumer consumer = new LogBackedMockConsumer(P0);
        consumer.append(P0, "a");
        consumer.append(P0, "poison");
        consumer.append(P0, "c");
        deadLetterFailuresLeft = 1;
        CommitAfterWriteLoop loop = loop(consumer, Duration.ZERO);

        loop.pollOnce();

        assertEquals("not committed past the poison record while its dead letter isn't stored",
                Long.valueOf(1), consumer.committedOffset(P0));
        assertTrue(deadLettered.isEmpty());

        loop.pollOnce();

        assertEquals(List.of("poison: malformed JSON"), deadLettered);
        assertEquals(Long.valueOf(3), consumer.committedOffset(P0));
        assertEquals(List.of("a", "poison", "poison", "c"), handled);
    }

    @Test
    public void partitionStaysPausedUntilBackoffElapses() {
        LogBackedMockConsumer consumer = new LogBackedMockConsumer(P0);
        consumer.append(P0, "a");
        failuresLeft.put("a", 1);
        CommitAfterWriteLoop loop = loop(consumer, Duration.ofHours(1));

        loop.pollOnce();
        loop.pollOnce();

        assertEquals("not retried before the backoff elapses", List.of("a"), handled);
        assertEquals(Set.of(P0), consumer.paused());
        assertNull(consumer.committedOffset(P0));
    }

    @Test
    public void failureOnOnePartitionDoesNotBlockTheOthers() {
        LogBackedMockConsumer consumer = new LogBackedMockConsumer(P0, P1);
        consumer.append(P0, "p0-a");
        consumer.append(P1, "p1-a");
        consumer.append(P1, "p1-b");
        failuresLeft.put("p0-a", 1);
        CommitAfterWriteLoop loop = loop(consumer, Duration.ofHours(1));

        loop.pollOnce();

        assertNull(consumer.committedOffset(P0));
        assertEquals(Long.valueOf(2), consumer.committedOffset(P1));
        assertTrue(handled.containsAll(List.of("p0-a", "p1-a", "p1-b")));
    }

    @Test
    public void stopEndsRunFromAnotherThread() throws InterruptedException {
        LogBackedMockConsumer consumer = new LogBackedMockConsumer(P0);
        CommitAfterWriteLoop loop = loop(consumer, Duration.ZERO);
        Thread runner = new Thread(loop::run);
        runner.start();

        loop.stop();
        runner.join(5_000);

        assertFalse("run() should return after stop()", runner.isAlive());
    }
}
