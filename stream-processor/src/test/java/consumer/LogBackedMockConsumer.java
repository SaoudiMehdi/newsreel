package consumer;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MockConsumer discards records once poll() has returned them, so seeking back can't
 * re-deliver anything, which is exactly the behaviour under test. This keeps a
 * per-partition log like a broker does, and serves every poll from the current position.
 */
final class LogBackedMockConsumer extends MockConsumer<String, String> {

    private final Map<TopicPartition, List<ConsumerRecord<String, String>>> logs = new HashMap<>();

    LogBackedMockConsumer(TopicPartition... partitions) {
        super("earliest");
        Map<TopicPartition, Long> beginning = new HashMap<>();
        for (TopicPartition tp : partitions) {
            beginning.put(tp, 0L);
            logs.put(tp, new ArrayList<>());
        }
        assign(beginning.keySet());
        updateBeginningOffsets(beginning);
    }

    void append(TopicPartition tp, String value) {
        List<ConsumerRecord<String, String>> log = logs.get(tp);
        log.add(new ConsumerRecord<>(tp.topic(), tp.partition(), log.size(), "key-" + log.size(), value));
    }

    /** Next offset to consume according to the last commit, or null if nothing was committed. */
    Long committedOffset(TopicPartition tp) {
        OffsetAndMetadata committed = committed(Set.of(tp)).get(tp);
        return committed == null ? null : committed.offset();
    }

    @Override
    public synchronized ConsumerRecords<String, String> poll(Duration timeout) {
        for (TopicPartition tp : assignment()) {
            if (paused().contains(tp)) continue;
            long position = position(tp);
            for (ConsumerRecord<String, String> record : logs.get(tp)) {
                if (record.offset() >= position) addRecord(record);
            }
        }
        return super.poll(timeout);
    }
}
