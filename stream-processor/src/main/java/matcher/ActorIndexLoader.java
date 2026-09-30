package matcher;

import com.imdb.common.model.Actor;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Keeps a {@link NameIndex} in sync with the compacted ActorTopic (ADR-0032, ADR-0033).
 * Reads every partition from the beginning without a consumer group (it replays, it
 * doesn't consume), becomes ready once it has caught up to the end offsets seen at start,
 * then keeps applying updates for as long as it runs.
 */
public final class ActorIndexLoader implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(ActorIndexLoader.class);

    private final Consumer<String, String> consumer;
    private final String topic;
    private final NameIndex index;
    private final CountDownLatch ready = new CountDownLatch(1);
    private volatile boolean running = true;

    public ActorIndexLoader(Consumer<String, String> consumer, String topic, NameIndex index) {
        this.consumer = consumer;
        this.topic = topic;
        this.index = index;
    }

    public boolean awaitReady(long timeout, TimeUnit unit) throws InterruptedException {
        return ready.await(timeout, unit);
    }

    public void stop() {
        running = false;
        consumer.wakeup();
    }

    @Override
    public void run() {
        try {
            List<TopicPartition> partitions = consumer.partitionsFor(topic).stream()
                    .map((PartitionInfo p) -> new TopicPartition(p.topic(), p.partition()))
                    .toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> endAtStart = consumer.endOffsets(partitions);
            log.info("Loading actor index from {} ({} partitions)", topic, partitions.size());

            while (running) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    apply(record);
                }
                if (ready.getCount() > 0 && caughtUp(endAtStart)) {
                    log.info("Actor index ready: {} matchable names", index.size());
                    ready.countDown();
                }
            }
        } catch (WakeupException e) {
            if (running) throw e;
        } finally {
            consumer.close();
        }
    }

    void apply(ConsumerRecord<String, String> record) {
        if (record.value() == null) { // tombstone
            if (record.key() != null) index.remove(record.key());
            return;
        }
        try {
            Actor actor = Actor.fromJson(record.value());
            Integer sitelinks = actor.getSitelinks();
            index.put(actor.getId(), actor.getName(), sitelinks == null ? 0 : sitelinks);
        } catch (RuntimeException e) {
            // A record that can't be decoded can't be matched; the index is best-effort.
            log.debug("Skipping undecodable actor record {}@{}: {}", record.partition(), record.offset(), e.getMessage());
        }
    }

    private boolean caughtUp(Map<TopicPartition, Long> endAtStart) {
        for (Map.Entry<TopicPartition, Long> end : endAtStart.entrySet()) {
            if (consumer.position(end.getKey()) < end.getValue()) return false;
        }
        return true;
    }
}
