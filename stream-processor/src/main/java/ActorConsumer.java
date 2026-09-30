import cassandra.CassandraConnector;
import com.datastax.driver.core.PreparedStatement;
import com.datastax.driver.core.exceptions.DriverException;
import com.imdb.common.config.AppConfig;
import com.imdb.common.contract.Topics;
import com.imdb.common.model.Actor;
import consumer.CommitAfterWriteLoop;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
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
 * Records go through {@link CommitAfterWriteLoop}: an offset is committed only after its
 * Cassandra write succeeds, a Cassandra failure rewinds the partition and retries with
 * backoff instead of committing past the record, and only a record that can never be
 * decoded is skipped. Replays are safe because writes are idempotent upserts (ADR-0009).
 */
public class ActorConsumer implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(ActorConsumer.class);

    private static final String TOPIC          = Topics.actor();
    private static final String BROKER         = AppConfig.get("kafka.broker",                "localhost:9092");
    private static final String GROUP_ID       = AppConfig.get("kafka.consumer.group.actor",  "imdb-actor-consumer");
    private static final String CASSANDRA_HOST = AppConfig.get("cassandra.host",              "localhost");
    private static final int    CASSANDRA_PORT = AppConfig.getInt("cassandra.port",           9042);

    private volatile boolean running = true;
    private volatile CommitAfterWriteLoop loop;

    public void shutdown() {
        running = false;
        CommitAfterWriteLoop current = loop;
        if (current != null) current.stop();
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
        KafkaConsumer<String, String> consumer = createConsumer();
        consumer.subscribe(Collections.singletonList(TOPIC));

        try (CassandraConnector connector = new CassandraConnector()) {
            connector.connectdb(CASSANDRA_HOST, CASSANDRA_PORT);

            final String insertQuery =
                "INSERT INTO " + CassandraConnector.KEYSPACE + ".actors (idActor, name, birthDate, birthPlace, gender) VALUES (?,?,?,?,?)";
            PreparedStatement ps = connector.getSession().prepare(insertQuery);

            loop = new CommitAfterWriteLoop("ActorConsumer", consumer, record -> {
                Actor actor = Actor.fromJson(record.value());
                connector.getSession().execute(ps.bind(actor.getId(), actor.getName(), actor.getBirthDate(),
                                                       actor.getBirthPlace(), actor.getGender()));
                log.info("Actor upserted: {} (partition={} offset={})", actor.getId(), record.partition(), record.offset());
            }, e -> e instanceof DriverException, Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofSeconds(30));

            if (running) loop.run();
        } catch (WakeupException e) {
            // expected on shutdown()
        } finally {
            consumer.close();
            log.info("ActorConsumer stopped cleanly.");
        }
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
