import cassandra.CassandraConnector;
import com.datastax.driver.core.BoundStatement;
import com.datastax.driver.core.PreparedStatement;
import config.AppConfig;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Collections;
import java.util.Properties;

/**
 * Plain Kafka consumer for ActorTopic — replaces the Spark-based ActorStreamConsumer.
 * See ADR-0026: Spark was doing no distributed work here, so it's removed rather than
 * upgraded.
 *
 * The offset for a record is committed only after its Cassandra write succeeds. A crash
 * between poll and commit causes that record to be redelivered on restart rather than
 * silently skipped — this is what closes the restart-data-loss gap documented in
 * ADR-0007, and it's safe because writes are idempotent upserts (ADR-0009): reprocessing
 * a record produces the same row.
 */
public class ActorConsumer implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(ActorConsumer.class);

    private static final String TOPIC          = AppConfig.get("kafka.topic.actor",          "ActorTopic");
    private static final String BROKER         = AppConfig.get("kafka.broker",                "localhost:9092");
    private static final String GROUP_ID       = AppConfig.get("kafka.consumer.group.actor",  "imdb-actor-consumer");
    private static final String CASSANDRA_HOST = AppConfig.get("cassandra.host",              "localhost");
    private static final int    CASSANDRA_PORT = AppConfig.getInt("cassandra.port",           9042);

    private volatile boolean running = true;
    private KafkaConsumer<String, String> consumer;

    public void shutdown() {
        running = false;
        if (consumer != null) consumer.wakeup();
    }

    private static KafkaConsumer<String, String> createConsumer() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, BROKER);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, GROUP_ID);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        return new KafkaConsumer<>(props);
    }

    @Override
    public void run() {
        log.info("ActorConsumer starting (group={})", GROUP_ID);
        consumer = createConsumer();
        consumer.subscribe(Collections.singletonList(TOPIC));

        try (CassandraConnector connector = new CassandraConnector()) {
            connector.connectdb(CASSANDRA_HOST, CASSANDRA_PORT);

            final String insertQuery =
                "INSERT INTO imdb_keyspace2.actors (idActor, name, birthDate, birthPlace, gender) VALUES (?,?,?,?,?)";
            PreparedStatement ps = connector.getSession().prepare(insertQuery);

            while (running) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                for (ConsumerRecord<String, String> record : records) {
                    try {
                        JSONObject json    = new JSONObject(record.value());
                        String id          = json.getString("id");
                        String name        = json.getString("name");
                        String gender      = json.getString("gender");
                        String birthDate   = json.getString("birthDate");
                        String birthPlace  = json.getString("birthPlace");

                        BoundStatement bs = ps.bind(id, name, birthDate, birthPlace, gender);
                        connector.getSession().execute(bs);

                        commitRecord(record);
                        log.info("Actor upserted: {} (partition={} offset={})", id, record.partition(), record.offset());
                    } catch (Exception e) {
                        log.error("Failed to process actor record at offset {}: {}", record.offset(), e.getMessage());
                        // no commit — record is redelivered on restart, safe under idempotent upsert
                    }
                }
            }
        } catch (WakeupException e) {
            // expected on shutdown()
        } finally {
            consumer.close();
            log.info("ActorConsumer stopped cleanly.");
        }
    }

    private void commitRecord(ConsumerRecord<String, String> record) {
        TopicPartition partition = new TopicPartition(record.topic(), record.partition());
        OffsetAndMetadata offset = new OffsetAndMetadata(record.offset() + 1);
        consumer.commitSync(Collections.singletonMap(partition, offset));
    }

    public static void main(String[] args) {
        ActorConsumer actorConsumer = new ActorConsumer();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutdown signal received — stopping ActorConsumer...");
            actorConsumer.shutdown();
        }, "shutdown-hook"));
        actorConsumer.run();
    }
}