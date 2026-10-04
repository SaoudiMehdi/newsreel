package consumer;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;

import java.time.Clock;
import java.time.Instant;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/**
 * {@link DeadLetters} on a Kafka topic (ADR-0044). Each envelope is sent synchronously,
 * keyed by the original key, and acknowledged by all replicas before the loop commits past
 * the original record. Dead letters are rare, so waiting for each one costs nothing.
 */
public final class KafkaDeadLetters implements DeadLetters, AutoCloseable {

    private final Producer<String, String> producer;
    private final String topic;
    private final Clock clock;

    public KafkaDeadLetters(String broker, String topic) {
        this(producer(broker), topic, Clock.systemUTC());
    }

    KafkaDeadLetters(Producer<String, String> producer, String topic, Clock clock) {
        this.producer = producer;
        this.topic = topic;
        this.clock = clock;
    }

    private static Producer<String, String> producer(String broker) {
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, broker);
        props.put(ProducerConfig.CLIENT_ID_CONFIG, "dead-letters");
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 30_000);
        props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 10_000);
        return new KafkaProducer<>(props);
    }

    @Override
    public void send(String consumerApp, ConsumerRecord<String, String> record, Exception cause) throws Exception {
        String envelope = DeadLetterEnvelope.of(consumerApp, record, cause, Instant.now(clock)).toJson();
        producer.send(new ProducerRecord<>(topic, record.key(), envelope)).get(35, TimeUnit.SECONDS);
    }

    @Override
    public void close() {
        producer.close();
    }
}
