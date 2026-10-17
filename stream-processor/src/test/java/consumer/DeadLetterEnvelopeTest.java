package consumer;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.json.JSONObject;
import org.junit.Test;

import java.time.Instant;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** ADR-0075: a dead letter keeps no more of a publisher's summary than the site stores. */
public class DeadLetterEnvelopeTest {

    private static DeadLetterEnvelope of(String topic, String value) {
        return DeadLetterEnvelope.of("NewsMatcher", new ConsumerRecord<>(topic, 0, 7, "k", value),
                new IllegalStateException("x"), Instant.parse("2026-10-17T10:00:00Z"));
    }

    @Test
    public void aNewsSummaryIsCutToAStandfirst() {
        String summary = "word ".repeat(200).strip();   // 999 characters
        String value = new JSONObject().put("id", "a").put("title", "T").put("summary", summary).toString();

        JSONObject kept = new JSONObject(of("NewsTopic", value).originalValue());

        assertTrue(kept.getString("summary").length() <= DeadLetterEnvelope.MAX_SUMMARY);
        assertTrue(kept.getString("summary").endsWith("word…"));
        assertEquals("T", kept.getString("title"));
    }

    @Test
    public void otherTopicsAndShortSummariesAreKeptVerbatim() {
        String actor = "{\"id\":\"Q1\",\"description\":\"" + "x".repeat(500) + "\"}";
        assertEquals(actor, of("ActorTopic", actor).originalValue());
        String shortOne = new JSONObject().put("id", "a").put("summary", "Short.").toString();
        assertEquals(new JSONObject(shortOne).toMap(), new JSONObject(of("NewsTopic", shortOne).originalValue()).toMap());
    }

    @Test
    public void anUnreadableNewsRecordIsKeptOnlyInPart() {
        String junk = "{not json " + "y".repeat(5_000);
        String kept = of("NewsTopic", junk).originalValue();
        assertEquals(DeadLetterEnvelope.MAX_UNREADABLE + 1, kept.length());
        assertEquals("{not json", of("NewsTopic", "{not json").originalValue());
    }
}
