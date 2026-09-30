import cassandra.CassandraConnector;
import com.datastax.driver.core.PreparedStatement;
import com.datastax.driver.core.exceptions.DriverException;
import com.imdb.common.config.AppConfig;
import com.imdb.common.contract.Topics;
import com.imdb.common.model.News;
import consumer.CommitAfterWriteLoop;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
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
 * upgraded. Records go through {@link CommitAfterWriteLoop}, as in ActorConsumer: commit
 * after the write, retry Cassandra failures with backoff, skip only undecodable records.
 *
 * Tag extraction is still the stopword-filtered word-frequency approach from ADR-0015,
 * kept here as a working placeholder so this module stays functional without any new
 * API keys. ADR-0033 (proposed) replaces this whole class with a NewsMatcher that
 * matches RSS articles against the Wikidata actor index (ADR-0032) and drops the tags;
 * ADR-0028's inline LLM call is deferred, not planned.
 */
public class NewsConsumer implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(NewsConsumer.class);

    private static final String TOPIC          = Topics.news();
    private static final String BROKER         = AppConfig.get("kafka.broker",               "localhost:9092");
    private static final String GROUP_ID       = AppConfig.get("kafka.consumer.group.news",  "imdb-news-consumer");
    private static final String CASSANDRA_HOST = AppConfig.get("cassandra.host",             "localhost");
    private static final int    CASSANDRA_PORT = AppConfig.getInt("cassandra.port",          9042);
    private static final String STOPWORDS_PATH = AppConfig.get("stopwords.path",             "src/main/resources/stopwords.txt");
    private static final int    TOP_WORDS      = 10;

    private volatile boolean running = true;
    private volatile CommitAfterWriteLoop loop;
    private Set<String> stopwords = Collections.emptySet();

    public void shutdown() {
        running = false;
        CommitAfterWriteLoop current = loop;
        if (current != null) current.stop();
    }

    // TODO(ADR-0033): removed along with this class when NewsMatcher lands — the feed's
    // own summary replaces word-frequency tags.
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
        KafkaConsumer<String, String> consumer = createConsumer();
        consumer.subscribe(Collections.singletonList(TOPIC));

        try (CassandraConnector connector = new CassandraConnector()) {
            connector.connectdb(CASSANDRA_HOST, CASSANDRA_PORT);

            final String insertQuery =
                "INSERT INTO " + CassandraConnector.KEYSPACE + ".newsTable (id, body, head, link, id_actor, publishTime, common_words) VALUES (?,?,?,?,?,?,?)";
            PreparedStatement ps = connector.getSession().prepare(insertQuery);

            loop = new CommitAfterWriteLoop("NewsConsumer", consumer, record -> {
                News news          = News.fromJson(record.value());
                String commonWords = processBody(news.getBody());
                connector.getSession().execute(ps.bind(news.getId(), news.getBody(), news.getHead(), news.getLink(),
                                                       news.getIdActor(), news.getPublishTime(), commonWords));
                log.info("News upserted: {} (partition={} offset={})", news.getId(), record.partition(), record.offset());
            }, e -> e instanceof DriverException, Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofSeconds(30));

            if (running) loop.run();
        } catch (WakeupException e) {
            // expected on shutdown()
        } finally {
            consumer.close();
            log.info("NewsConsumer stopped cleanly.");
        }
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