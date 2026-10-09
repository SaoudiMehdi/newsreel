package readapi.infrastructure.kafka;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import readapi.domain.model.DeadLetter;
import readapi.domain.port.DeadLetterReader;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Kafka adapter against Kafka's MockConsumer: no broker. */
class KafkaDeadLetterReaderTest {

    private static final String TOPIC = "DeadLetterTopic";
    private static final TopicPartition P0 = new TopicPartition(TOPIC, 0);

    private static String envelope(long offset, String failedAt) {
        return "{\"originalTopic\":\"NewsTopic\",\"originalPartition\":1,\"originalOffset\":" + offset
                + ",\"originalKey\":\"key" + offset + "\",\"originalValue\":\"{not json\",\"failureType\":\"UNPROCESSABLE\","
                + "\"exceptionClass\":\"org.json.JSONException\",\"exceptionMessage\":\"bad\",\"stackTrace\":\"at x\","
                + "\"consumerApp\":\"NewsMatcher\",\"failedAt\":\"" + failedAt + "\",\"attemptCount\":1}";
    }

    /** A topic whose partition holds offsets [first, first + values.length). */
    private static MockConsumer<String, String> topicWith(long first, String... values) {
        MockConsumer<String, String> consumer = new MockConsumer<>("earliest");
        Node node = new Node(0, "localhost", 9092);
        consumer.updatePartitions(TOPIC, List.of(new PartitionInfo(TOPIC, 0, node, new Node[]{node}, new Node[]{node})));
        Map<TopicPartition, Long> begin = new HashMap<>(Map.of(P0, first));
        consumer.updateBeginningOffsets(begin);
        consumer.updateEndOffsets(Map.of(P0, first + values.length));
        consumer.schedulePollTask(() -> {
            long position = consumer.position(P0);
            for (long o = position; o < first + values.length; o++) {
                consumer.addRecord(new ConsumerRecord<>(TOPIC, 0, o, "k", values[(int) (o - first)]));
            }
        });
        return consumer;
    }

    @Test
    void readsOnlyTheNewestAndCountsAllRetained() {
        MockConsumer<String, String> consumer = topicWith(100,
                envelope(1, "2026-10-01T00:00:00Z"), envelope(2, "2026-10-02T00:00:00Z"), envelope(3, "2026-10-03T00:00:00Z"));
        DeadLetterReader.Snapshot s = new KafkaDeadLetterReader(() -> consumer, TOPIC).newest(2);

        assertEquals(3, s.retained());
        assertEquals(List.of(2L, 3L), s.newest().stream().map(DeadLetter::originalOffset).toList(), "the last 2 only");
        DeadLetter d = s.newest().get(1);
        assertEquals("NewsTopic", d.originalTopic());
        assertEquals("{not json", d.originalValue());
        assertEquals("org.json.JSONException", d.exceptionClass());
        assertEquals(Instant.parse("2026-10-03T00:00:00Z"), d.failedAt());
    }

    @Test
    void anUnreadableEnvelopeIsSkipped() {
        MockConsumer<String, String> consumer = topicWith(0, "not an envelope", envelope(5, "2026-10-01T00:00:00Z"));
        DeadLetterReader.Snapshot s = new KafkaDeadLetterReader(() -> consumer, TOPIC).newest(10);
        assertEquals(2, s.retained());
        assertEquals(1, s.newest().size());
    }

    @Test
    void anEmptyTopicHasNoDeadLetters() {
        DeadLetterReader.Snapshot s = new KafkaDeadLetterReader(() -> topicWith(0), TOPIC).newest(10);
        assertEquals(0, s.retained());
        assertTrue(s.newest().isEmpty());
    }

    @Test
    void aMissingTopicHasNoDeadLetters() {
        MockConsumer<String, String> consumer = new MockConsumer<>("earliest");
        assertEquals(0, new KafkaDeadLetterReader(() -> consumer, TOPIC).newest(10).retained());
    }

    @Test
    void atMostTwoReadsRunAtOnce() throws Exception {
        // ADR-0059: each read opens its own consumer, so a burst of requests is refused, not queued.
        java.util.concurrent.CountDownLatch inFlight = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        KafkaDeadLetterReader reader = new KafkaDeadLetterReader(() -> {
            inFlight.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return topicWith(0);
        }, TOPIC);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> reader.newest(10));
            var second = pool.submit(() -> reader.newest(10));
            assertTrue(inFlight.await(5, java.util.concurrent.TimeUnit.SECONDS), "two reads in flight");
            assertEquals(KafkaDeadLetterReader.MAX_CONCURRENT_READS, 2);
            assertThrows(DeadLetterReader.BusyException.class, () -> reader.newest(10));
            release.countDown();
            first.get(5, java.util.concurrent.TimeUnit.SECONDS);
            second.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(0, reader.newest(10).retained(), "each read gives its slot back");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void kafkaFailuresBecomeUnavailable() {
        MockConsumer<String, String> consumer = topicWith(0, envelope(1, "2026-10-01T00:00:00Z"));
        consumer.setPollException(new org.apache.kafka.common.KafkaException("broker down"));
        assertThrows(DeadLetterReader.UnavailableException.class,
                () -> new KafkaDeadLetterReader(() -> consumer, TOPIC).newest(10));
    }

    @Test
    void missingFieldsAreNull() {
        DeadLetter d = KafkaDeadLetterReader.parse(new ConsumerRecord<>(TOPIC, 0, 0, null, "{\"originalTopic\":\"ActorTopic\"}"));
        assertEquals("ActorTopic", d.originalTopic());
        assertNull(d.originalKey());
        assertNull(d.failedAt());
    }
}
