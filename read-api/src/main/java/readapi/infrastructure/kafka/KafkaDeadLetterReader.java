package readapi.infrastructure.kafka;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import readapi.domain.model.DeadLetter;
import readapi.domain.port.DeadLetterReader;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/**
 * {@link DeadLetterReader} on DeadLetterTopic (ADR-0044). Each call uses its own short-lived
 * consumer with no group: nothing is committed, and the pipeline's consumers are unaffected.
 * It reads only the last {@code max} records of each partition, so a page view costs a few
 * small fetches however many dead letters are retained.
 */
@Component
@Profile("!dev")
class KafkaDeadLetterReader implements DeadLetterReader {

    private static final Logger log = LoggerFactory.getLogger(KafkaDeadLetterReader.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    /** Reads at once: each opens its own consumer, so they're capped (ADR-0059). */
    static final int MAX_CONCURRENT_READS = 2;

    private final Supplier<Consumer<String, String>> consumers;
    private final String topic;
    private final Semaphore reads = new Semaphore(MAX_CONCURRENT_READS);

    @Autowired
    KafkaDeadLetterReader(@Value("${deadletters.bootstrap-servers}") String bootstrapServers,
                          @Value("${deadletters.topic}") String topic) {
        this(() -> consumer(bootstrapServers), topic);
    }

    KafkaDeadLetterReader(Supplier<Consumer<String, String>> consumers, String topic) {
        this.consumers = consumers;
        this.topic = topic;
    }

    private static Consumer<String, String> consumer(String bootstrapServers) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.CLIENT_ID_CONFIG, "read-api-dead-letters");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, (int) TIMEOUT.toMillis());
        return new KafkaConsumer<>(props);
    }

    @Override
    public Snapshot newest(int max) {
        if (!reads.tryAcquire()) {
            throw new BusyException(MAX_CONCURRENT_READS + " dead-letter reads already running");
        }
        try {
            return read(max);
        } finally {
            reads.release();
        }
    }

    private Snapshot read(int max) {
        try (Consumer<String, String> consumer = consumers.get()) {
            List<PartitionInfo> infos = consumer.partitionsFor(topic, TIMEOUT);
            if (infos == null || infos.isEmpty()) return new Snapshot(0, List.of());
            List<TopicPartition> partitions = infos.stream().map(p -> new TopicPartition(p.topic(), p.partition())).toList();
            consumer.assign(partitions);
            Map<TopicPartition, Long> begin = consumer.beginningOffsets(partitions, TIMEOUT);
            Map<TopicPartition, Long> end = consumer.endOffsets(partitions, TIMEOUT);
            long retained = 0;
            for (TopicPartition p : partitions) {
                retained += end.get(p) - begin.get(p);
                consumer.seek(p, Math.max(begin.get(p), end.get(p) - max));
            }

            List<DeadLetter> letters = new ArrayList<>();
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            while (partitions.stream().anyMatch(p -> consumer.position(p) < end.get(p))) {
                if (System.nanoTime() > deadline) {
                    throw new UnavailableException("Couldn't read " + topic + " to its end in " + TIMEOUT.toSeconds() + " s", null);
                }
                for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(200))) {
                    if (r.offset() >= end.get(new TopicPartition(r.topic(), r.partition()))) continue;
                    DeadLetter d = parse(r);
                    if (d != null) letters.add(d);
                }
            }
            return new Snapshot(retained, letters);
        } catch (UnavailableException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new UnavailableException("Couldn't read " + topic + ": " + e.getMessage(), e);
        }
    }

    /** One envelope; null (and a warning) if it isn't one. */
    static DeadLetter parse(ConsumerRecord<String, String> r) {
        try {
            JsonNode n = JSON.readTree(r.value());
            return new DeadLetter(text(n, "originalTopic"), n.path("originalPartition").asInt(),
                    n.path("originalOffset").asLong(), text(n, "originalKey"), text(n, "originalValue"),
                    text(n, "exceptionClass"), text(n, "exceptionMessage"), text(n, "stackTrace"),
                    text(n, "consumerApp"), instant(text(n, "failedAt")));
        } catch (RuntimeException e) {
            log.warn("Skipping an unreadable envelope at {}-{}@{}: {}", r.topic(), r.partition(), r.offset(), e.getMessage());
            return null;
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        return v.isMissingNode() || v.isNull() ? null : v.asString();
    }

    private static Instant instant(String iso) {
        if (iso == null) return null;
        try {
            return Instant.parse(iso);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
