import com.newsreel.common.config.AppConfig;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;

import java.util.Properties;

/** The one Kafka producer configuration used by every job in this module. */
final class KafkaProducers {

    private static final String BROKER = AppConfig.get("kafka.broker", "localhost:9092");

    private KafkaProducers() {}

    static Producer<String, String> create(String clientId) {
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,      BROKER);
        props.put(ProducerConfig.CLIENT_ID_CONFIG,              clientId);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,   StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG,                   "all");
        props.put(ProducerConfig.RETRIES_CONFIG,                3);
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG,     true); // removes the duplicate-on-retry case (ADR-0003)
        return new KafkaProducer<>(props);
    }
}
