package consumer;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class KafkaDeadLettersTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-05T08:00:00Z"), ZoneOffset.UTC);
    private static final ConsumerRecord<String, String> POISON =
            new ConsumerRecord<>("NewsTopic", 2, 41, "abc123", "{not json");

    @Test
    public void envelopeKeepsTheOriginalVerbatimAndWhy() {
        MockProducer<String, String> producer = new MockProducer<>(true, null, new StringSerializer(), new StringSerializer());
        KafkaDeadLetters deadLetters = new KafkaDeadLetters(producer, "DeadLetterTopic", CLOCK);

        try {
            deadLetters.send("NewsMatcher", POISON, new IllegalArgumentException("malformed JSON"));
        } catch (Exception e) {
            fail(e.toString());
        }

        ProducerRecord<String, String> sent = producer.history().get(0);
        assertEquals("DeadLetterTopic", sent.topic());
        assertEquals("keyed like the original", "abc123", sent.key());
        DeadLetterEnvelope env = DeadLetterEnvelope.fromJson(sent.value());
        assertEquals("NewsTopic", env.originalTopic());
        assertEquals(2, env.originalPartition());
        assertEquals(41, env.originalOffset());
        assertEquals("{not json", env.originalValue());
        assertEquals("java.lang.IllegalArgumentException", env.exceptionClass());
        assertEquals("malformed JSON", env.exceptionMessage());
        assertEquals("NewsMatcher", env.consumerApp());
        assertEquals(Instant.parse("2026-10-05T08:00:00Z"), env.failedAt());
        assertTrue(env.stackTrace().startsWith("java.lang.IllegalArgumentException: malformed JSON"));
    }

    @Test
    public void aFailedSendIsReportedSoTheLoopRetries() {
        MockProducer<String, String> producer = new MockProducer<>(false, null, new StringSerializer(), new StringSerializer());
        KafkaDeadLetters deadLetters = new KafkaDeadLetters(producer, "DeadLetterTopic", CLOCK);
        Thread failer = new Thread(() -> {
            while (producer.history().isEmpty()) Thread.onSpinWait();
            producer.errorNext(new RuntimeException("broker down"));
        });
        failer.start();

        try {
            deadLetters.send("NewsMatcher", POISON, new IllegalArgumentException("malformed JSON"));
            fail("a failed send must throw");
        } catch (Exception expected) {
            assertTrue(expected.toString(), expected.toString().contains("broker down"));
        }
    }

    @Test
    public void tombstoneAndKeylessRecordsAreEnvelopedToo() {
        String json = DeadLetterEnvelope.of("ActorConsumer", new ConsumerRecord<>("ActorTopic", 0, 7, null, null),
                new NullPointerException(), Instant.parse("2026-10-05T08:00:00Z")).toJson();
        DeadLetterEnvelope env = DeadLetterEnvelope.fromJson(json);
        assertNull(env.originalKey());
        assertNull(env.originalValue());
        assertNull(env.exceptionMessage());
        assertTrue(json.contains("\"failureType\":\"UNPROCESSABLE\""));
    }

    @Test
    public void stackTraceIsCapped() {
        Exception deep = new IllegalStateException("deep");
        StackTraceElement[] frames = new StackTraceElement[200];
        for (int i = 0; i < 200; i++) frames[i] = new StackTraceElement("C", "m" + i, "C.java", i);
        deep.setStackTrace(frames);
        DeadLetterEnvelope env = DeadLetterEnvelope.of("x", POISON, deep, Instant.EPOCH);
        assertEquals(15, env.stackTrace().split("\n").length);
    }
}
