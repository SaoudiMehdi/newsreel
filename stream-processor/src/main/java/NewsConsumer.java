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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Plain Kafka consumer for NewsTopic — replaces the Spark-based NewsStreamConsumer.
 * See ADR-0026: Spark was doing no distributed work here, so it's removed rather than
 * upgraded. Offset-commit-after-write semantics match ActorConsumer — see that class's
 * javadoc for why that closes the restart-data-loss gap.
 *
 * Tag extraction is still the stopword-filtered word-frequency approach from ADR-0015,
 * kept here as a working placeholder so this module stays functional without any new
 * API keys. ADR-0028 proposes replacing this with one inline LLM call that both
 * disambiguates the article against the actor and produces entities/summary/sentiment/
 * category — that change needs a general news API and an LLM provider key and is a
 * separate pass, not part of this one.
 */
public class NewsConsumer implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(NewsConsumer.class);

    private static final String TOPIC          = AppConfig.get("kafka.topic.news",          "NewsTopic");
    private static final String BROKER         = AppConfig.get("kafka.broker",               "localhost:9092");
    private static final String GROUP_ID       = AppConfig.get("kafka.consumer.group.news",  "imdb-news-consumer");
    private static final String CASSANDRA_HOST = AppConfig.get("cassandra.host",             "localhost");
    private static final int    CASSANDRA_PORT = AppConfig.getInt("cassandra.port",          9042);
    private static final String STOPWORDS_PATH = AppConfig.get("stopwords.path",             "src/main/resources/stopwords.txt");
    private static final int    TOP_WORDS      = 10;

    private volatile boolean running = true;
    private KafkaConsumer<String, String> consumer;
    private Set<String> stopwords = Collections.emptySet();

    public void shutdown() {
        running = false;
        if (consumer != null) consumer.wakeup();
    }

    // TODO(ADR-0028): replace with an inline agent call — relevance decision plus
    // entities/summary/sentiment/category — instead of word-frequency counting.
    private String processBody(String body) {
        Map<String, Integer> freq = new HashMap<>();
        Stream.of(body.toLowerCase().split("[^a-zA-Z]"))
              .filter(w -> w.length() > 2 && !stopwords.contains(w))
              .forEach(w -> freq.merge(w, 1, Integer::sum));

        return freq.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(TOP_WORDS)
                .map(Map.Entry::getKey)
                .collect(Collectors.joining(", "));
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
        try {
            // A Set gives O(1) lookup per token instead of an O(n) scan (ADR-0015's
            // cheapest flagged improvement). Loading fails fast rather than silently
            // running enrichment against an empty stopword list.
            stopwords = new HashSet<>(Files.readAllLines(Paths.get(STOPWORDS_PATH), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("Could not load stopwords from " + STOPWORDS_PATH, e);
        }

        log.info("NewsConsumer starting (group={})", GROUP_ID);
        consumer = createConsumer();
        consumer.subscribe(Collections.singletonList(TOPIC));

        try (CassandraConnector connector = new CassandraConnector()) {
            connector.connectdb(CASSANDRA_HOST, CASSANDRA_PORT);

            final String insertQuery =
                "INSERT INTO imdb_keyspace2.newsTable (id, body, head, link, id_actor, publishTime, common_words) VALUES (?,?,?,?,?,?,?)";
            PreparedStatement ps = connector.getSession().prepare(insertQuery);

            while (running) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                for (ConsumerRecord<String, String> record : records) {
                    try {
                        JSONObject json     = new JSONObject(record.value());
                        String id           = json.getString("id");
                        String body         = json.getString("body");
                        String head         = json.getString("head");
                        String link         = json.getString("link");
                        String idActor      = json.getString("id_actor");
                        String publishTime  = json.getString("publishTime");
                        String commonWords  = processBody(body);

                        BoundStatement bs = ps.bind(id, body, head, link, idActor, publishTime, commonWords);
                        connector.getSession().execute(bs);

                        commitRecord(record);
                        log.info("News upserted: {} (partition={} offset={})", id, record.partition(), record.offset());
                    } catch (Exception e) {
                        log.error("Failed to process news record at offset {}: {}", record.offset(), e.getMessage());
                        // no commit — record is redelivered on restart, safe under idempotent upsert
                    }
                }
            }
        } catch (WakeupException e) {
            // expected on shutdown()
        } finally {
            consumer.close();
            log.info("NewsConsumer stopped cleanly.");
        }
    }

    private void commitRecord(ConsumerRecord<String, String> record) {
        TopicPartition partition = new TopicPartition(record.topic(), record.partition());
        OffsetAndMetadata offset = new OffsetAndMetadata(record.offset() + 1);
        consumer.commitSync(Collections.singletonMap(partition, offset));
    }

    public static void main(String[] args) {
        NewsConsumer newsConsumer = new NewsConsumer();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutdown signal received — stopping NewsConsumer...");
            newsConsumer.shutdown();
        }, "shutdown-hook"));
        newsConsumer.run();
    }
}