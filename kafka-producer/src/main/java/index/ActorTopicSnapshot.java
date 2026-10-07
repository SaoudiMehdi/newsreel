package index;

import com.newsreel.common.model.Actor;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the index currently in the compacted ActorTopic (ADR-0042): the latest record per
 * Wikidata id, replayed from the beginning without a consumer group, as a fingerprint per id.
 * Tombstones remove the id; a record that can't be decoded counts as absent, so the next
 * sync republishes that actor.
 */
public final class ActorTopicSnapshot {

    private ActorTopicSnapshot() {}

    /**
     * @param consumer used once and not closed here; it must have no group (assign, not subscribe)
     * @throws IllegalStateException if the topic can't be read to its end within {@code timeout}
     */
    public static Map<String, Long> read(Consumer<String, String> consumer, String topic, Duration timeout) {
        List<PartitionInfo> infos = consumer.partitionsFor(topic, timeout);
        if (infos == null || infos.isEmpty()) {
            throw new IllegalStateException("Topic " + topic + " has no partitions (does it exist?)");
        }
        List<TopicPartition> partitions = infos.stream().map(p -> new TopicPartition(p.topic(), p.partition())).toList();
        consumer.assign(partitions);
        consumer.seekToBeginning(partitions);
        Map<TopicPartition, Long> end = consumer.endOffsets(partitions, timeout);

        Map<String, Long> index = new HashMap<>();
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!caughtUp(consumer, end)) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("Couldn't read " + topic + " to its end within " + timeout.toSeconds() + " s");
            }
            for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                apply(index, record);
            }
        }
        return index;
    }

    static void apply(Map<String, Long> index, ConsumerRecord<String, String> record) {
        if (record.key() == null) return;
        if (record.value() == null) {
            index.remove(record.key());
            return;
        }
        try {
            index.put(record.key(), IndexDelta.fingerprint(Actor.fromJson(record.value())));
        } catch (RuntimeException e) {
            index.remove(record.key());
        }
    }

    private static boolean caughtUp(Consumer<String, String> consumer, Map<TopicPartition, Long> end) {
        for (Map.Entry<TopicPartition, Long> e : end.entrySet()) {
            if (consumer.position(e.getKey()) < e.getValue()) return false;
        }
        return true;
    }
}
