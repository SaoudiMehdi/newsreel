import com.newsreel.common.config.AppConfig;
import com.newsreel.common.contract.Topics;
import consumer.DeadLetterEnvelope;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Re-publishes dead letters to the topic they came from (ADR-0044, ADR-0020's replay), once
 * whatever made them unprocessable is fixed. Safe to run more than once: the consumers'
 * writes are idempotent upserts (ADR-0009), and a record that still can't be processed
 * simply becomes a dead letter again.
 *
 * <pre>
 *   DeadLetterReplayer [--topic NewsTopic] [--since 2026-10-05T00:00:00Z] [--dry-run]
 * </pre>
 *
 * Reads the whole DeadLetterTopic (no consumer group, nothing is committed), keeps the
 * envelopes matching the filters, and sends each original key and value back verbatim.
 * {@code --dry-run} only lists them.
 */
public final class DeadLetterReplayer {

    private static final Logger log = LoggerFactory.getLogger(DeadLetterReplayer.class);
    private static final String BROKER = AppConfig.get("kafka.broker", "localhost:9092");

    private DeadLetterReplayer() {}

    public static void main(String[] args) throws Exception {
        List<String> a = List.of(args);
        String onlyTopic = value(a, "--topic");
        Instant since = value(a, "--since") == null ? null : Instant.parse(value(a, "--since"));
        boolean dryRun = a.contains("--dry-run");

        List<DeadLetterEnvelope> letters = readAll(Topics.deadLetter(), Duration.ofSeconds(60));
        List<DeadLetterEnvelope> chosen = select(letters, onlyTopic, since);
        log.info("{} dead letters in {}, {} selected{}", letters.size(), Topics.deadLetter(), chosen.size(),
                dryRun ? " (dry run: nothing is sent)" : "");
        for (DeadLetterEnvelope e : chosen) {
            log.info("  {} {}@{} key={} failed at {} in {}: {}", dryRun ? "would replay" : "replaying",
                    e.originalTopic(), e.originalOffset(), e.originalKey(), e.failedAt(), e.consumerApp(), e.exceptionMessage());
        }
        if (dryRun || chosen.isEmpty()) return;

        try (Producer<String, String> producer = producer()) {
            for (DeadLetterEnvelope e : chosen) {
                producer.send(toRecord(e)).get();
            }
        }
        log.info("Replayed {} records", chosen.size());
    }

    /** The envelopes to replay: from {@code onlyTopic} if given, that failed at or after {@code since} if given. */
    static List<DeadLetterEnvelope> select(List<DeadLetterEnvelope> letters, String onlyTopic, Instant since) {
        List<DeadLetterEnvelope> out = new ArrayList<>();
        for (DeadLetterEnvelope e : letters) {
            if (onlyTopic != null && !onlyTopic.equals(e.originalTopic())) continue;
            if (since != null && e.failedAt().isBefore(since)) continue;
            out.add(e);
        }
        return out;
    }

    /** The original record, verbatim, back to its topic. */
    static ProducerRecord<String, String> toRecord(DeadLetterEnvelope e) {
        return new ProducerRecord<>(e.originalTopic(), e.originalKey(), e.originalValue());
    }

    private static List<DeadLetterEnvelope> readAll(String topic, Duration timeout) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, BROKER);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        List<DeadLetterEnvelope> out = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            List<TopicPartition> partitions = consumer.partitionsFor(topic, timeout).stream()
                    .map(p -> new TopicPartition(p.topic(), p.partition())).toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> end = consumer.endOffsets(partitions, timeout);
            long deadline = System.nanoTime() + timeout.toNanos();
            while (end.entrySet().stream().anyMatch(e -> consumer.position(e.getKey()) < e.getValue())) {
                if (System.nanoTime() > deadline) throw new IllegalStateException("Couldn't read " + topic + " to its end");
                for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(500))) {
                    try {
                        out.add(DeadLetterEnvelope.fromJson(r.value()));
                    } catch (RuntimeException ex) {
                        log.warn("Skipping an unreadable envelope at {}@{}: {}", r.partition(), r.offset(), ex.getMessage());
                    }
                }
            }
        }
        return out;
    }

    private static Producer<String, String> producer() {
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, BROKER);
        props.put(ProducerConfig.CLIENT_ID_CONFIG, "DeadLetterReplayer");
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        return new KafkaProducer<>(props);
    }

    private static String value(List<String> args, String flag) {
        int i = args.indexOf(flag);
        return i >= 0 && i + 1 < args.size() ? args.get(i + 1) : null;
    }
}
