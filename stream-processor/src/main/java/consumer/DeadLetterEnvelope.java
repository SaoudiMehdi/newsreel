package consumer;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import com.newsreel.common.contract.Topics;
import org.json.JSONObject;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Instant;

/**
 * The record written to DeadLetterTopic (ADR-0020's envelope, ADR-0044): enough to diagnose
 * the failure and replay the original record without the source topic, whose retention may
 * have expired by then. The original value is kept verbatim, except a news article's summary:
 * only its standfirst is kept, as everywhere else (ADR-0075), since dead letters stay 30 days.
 */
public record DeadLetterEnvelope(String originalTopic, int originalPartition, long originalOffset,
                                 String originalKey, String originalValue, String exceptionClass,
                                 String exceptionMessage, String stackTrace, String consumerApp, Instant failedAt) {

    /** Every dead letter is a record retrying can't fix (transient failures are retried, not dead-lettered). */
    public static final String FAILURE_TYPE = "UNPROCESSABLE";
    private static final int MAX_STACK_LINES = 15;

    public static DeadLetterEnvelope of(String consumerApp, ConsumerRecord<String, String> record, Exception cause,
                                        Instant failedAt) {
        return new DeadLetterEnvelope(record.topic(), record.partition(), record.offset(), record.key(),
                kept(record.topic(), record.value()), cause.getClass().getName(), cause.getMessage(),
                stackTrace(cause), consumerApp, failedAt);
    }

    public String toJson() {
        return new JSONObject()
                .put("originalTopic", originalTopic)
                .put("originalPartition", originalPartition)
                .put("originalOffset", originalOffset)
                .put("originalKey", originalKey == null ? JSONObject.NULL : originalKey)
                .put("originalValue", originalValue == null ? JSONObject.NULL : originalValue)
                .put("failureType", FAILURE_TYPE)
                .put("exceptionClass", exceptionClass)
                .put("exceptionMessage", exceptionMessage == null ? JSONObject.NULL : exceptionMessage)
                .put("stackTrace", stackTrace)
                .put("consumerApp", consumerApp)
                .put("failedAt", failedAt.toString())
                .put("attemptCount", 1)
                .toString();
    }

    public static DeadLetterEnvelope fromJson(String json) {
        JSONObject o = new JSONObject(json);
        return new DeadLetterEnvelope(o.getString("originalTopic"), o.getInt("originalPartition"),
                o.getLong("originalOffset"), o.isNull("originalKey") ? null : o.getString("originalKey"),
                o.isNull("originalValue") ? null : o.getString("originalValue"), o.getString("exceptionClass"),
                o.isNull("exceptionMessage") ? null : o.getString("exceptionMessage"), o.optString("stackTrace"),
                o.getString("consumerApp"), Instant.parse(o.getString("failedAt")));
    }

    /** Longest summary kept in a dead letter: the standfirst NewsMatcher stores (ADR-0075). */
    static final int MAX_SUMMARY = 240;
    /** Longest value kept when a news record can't even be read as JSON. */
    static final int MAX_UNREADABLE = 1_000;

    /** The value as kept: a NewsTopic article with its summary cut to a standfirst. */
    static String kept(String topic, String value) {
        if (value == null || !Topics.news().equals(topic)) return value;
        try {
            JSONObject article = new JSONObject(value);
            String summary = article.optString("summary", null);
            if (summary != null && summary.length() > MAX_SUMMARY) {
                int cut = summary.lastIndexOf(' ', MAX_SUMMARY - 1);
                if (cut < MAX_SUMMARY / 2) cut = MAX_SUMMARY - 1;
                article.put("summary", summary.substring(0, cut).stripTrailing() + "…");
            }
            return article.toString();
        } catch (org.json.JSONException e) {
            // Unreadable, so never replayable as is: keep enough to diagnose it
            return value.length() <= MAX_UNREADABLE ? value : value.substring(0, MAX_UNREADABLE) + "…";
        }
    }

    private static String stackTrace(Exception e) {
        StringWriter out = new StringWriter();
        e.printStackTrace(new PrintWriter(out));
        String[] lines = out.toString().split("\\R");
        return String.join("\n", java.util.Arrays.copyOf(lines, Math.min(lines.length, MAX_STACK_LINES)));
    }
}
