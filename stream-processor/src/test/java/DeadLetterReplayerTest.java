import consumer.DeadLetterEnvelope;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class DeadLetterReplayerTest {

    private static DeadLetterEnvelope letter(String topic, String key, String value, String failedAt) {
        return new DeadLetterEnvelope(topic, 0, 1, key, value, "java.lang.IllegalArgumentException", "bad",
                "", "NewsMatcher", Instant.parse(failedAt));
    }

    private final List<DeadLetterEnvelope> letters = List.of(
            letter("NewsTopic", "n1", "{a", "2026-10-01T00:00:00Z"),
            letter("ActorTopic", "nm1", "{b", "2026-10-03T00:00:00Z"),
            letter("NewsTopic", "n2", "{c", "2026-10-05T00:00:00Z"));

    @Test
    public void selectsEverythingWithoutFilters() {
        assertEquals(3, DeadLetterReplayer.select(letters, null, null).size());
    }

    @Test
    public void filtersByOriginalTopicAndFailureTime() {
        assertEquals(List.of("n1", "n2"), DeadLetterReplayer.select(letters, "NewsTopic", null).stream()
                .map(DeadLetterEnvelope::originalKey).toList());
        assertEquals(List.of("nm1", "n2"), DeadLetterReplayer.select(letters, null, Instant.parse("2026-10-03T00:00:00Z"))
                .stream().map(DeadLetterEnvelope::originalKey).toList());
    }

    @Test
    public void replaysTheOriginalVerbatimToItsTopic() {
        ProducerRecord<String, String> r = DeadLetterReplayer.toRecord(letters.get(1));
        assertEquals("ActorTopic", r.topic());
        assertEquals("nm1", r.key());
        assertEquals("{b", r.value());
        assertNull("no partition forced: the key decides, as for the original", r.partition());
    }
}
