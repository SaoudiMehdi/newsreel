import cassandra.CassandraConnector;
import com.newsreel.common.config.AppConfig;
import com.newsreel.common.contract.Topics;
import com.newsreel.common.metrics.MetricsServer;
import com.newsreel.common.model.Article;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.DriverException;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import consumer.CommitAfterWriteLoop;
import consumer.KafkaDeadLetters;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.binder.kafka.KafkaClientMetrics;
import matcher.ActorIndexLoader;
import matcher.ActorRefs;
import matcher.NameIndex;
import matcher.RoleClassifier;
import matcher.RoleClassifier.Role;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Matches every NewsTopic article against the whole actor index and stores the matches
 * (ADR-0033). Replaces NewsConsumer: there's no per-actor news fetch any more; FeedPoller
 * publishes every article from the feeds and the actor link is made here.
 *
 * - The actor index is read from the compacted ActorTopic into memory ({@link ActorIndexLoader})
 *   and kept up to date while this runs.
 * - Matched articles go to {@code news} (by id) and {@code news_by_actor} (one row per actor,
 *   newest first), with each actor's {@code role}: subject or mentioned ({@link RoleClassifier},
 *   ADR-0039). A namesake that loses to a better-known actor of the same name isn't stored.
 *   Unmatched articles are not stored: they stay in NewsTopic until retention,
 *   so growing the index and resetting this consumer group re-matches them (ADR-0002).
 * - Records go through {@link CommitAfterWriteLoop}, as in ActorConsumer.
 */
public class NewsMatcher implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(NewsMatcher.class);

    private static final String BROKER         = AppConfig.get("kafka.broker",              "localhost:9092");
    private static final String GROUP_ID       = AppConfig.get("kafka.consumer.group.news", "newsreel-news-matcher");
    private static final String CASSANDRA_HOST = AppConfig.get("cassandra.host",            "localhost");
    private static final int    CASSANDRA_PORT = AppConfig.getInt("cassandra.port",         9042);
    // A fresh ActorTopic is empty while IndexSync runs; don't match against a near-empty index.
    private static final int    MIN_INDEX_NAMES = AppConfig.getInt("matcher.minIndexNames", 10_000);

    private volatile boolean running = true;
    private volatile CommitAfterWriteLoop loop;
    private volatile ActorIndexLoader loader;

    public void shutdown() {
        running = false;
        CommitAfterWriteLoop currentLoop = loop;
        if (currentLoop != null) currentLoop.stop();
        ActorIndexLoader currentLoader = loader;
        if (currentLoader != null) currentLoader.stop();
    }

    private static KafkaConsumer<String, String> createConsumer(String groupId) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, BROKER);
        if (groupId != null) props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        return new KafkaConsumer<>(props);
    }

    @Override
    public void run() {
        NameIndex index = new NameIndex();
        loader = new ActorIndexLoader(createConsumer(null), Topics.actor(), index, MIN_INDEX_NAMES);
        Thread loaderThread = new Thread(loader, "actor-index-loader");
        loaderThread.setDaemon(true);
        loaderThread.start();
        try {
            while (running && !loader.awaitReady(30, TimeUnit.SECONDS)) {
                log.info("Waiting for the actor index ({} names loaded so far)...", index.size());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (!running) return;

        log.info("NewsMatcher starting (group={}, {} matchable names)", GROUP_ID, index.size());
        KafkaConsumer<String, String> consumer = createConsumer(GROUP_ID);
        consumer.subscribe(Collections.singletonList(Topics.news()));
        new KafkaClientMetrics(consumer).bindTo(Metrics.globalRegistry); // consumer lag (ADR-0045)

        try (CassandraConnector connector = new CassandraConnector();
             KafkaDeadLetters deadLetters = new KafkaDeadLetters(BROKER, Topics.deadLetter())) {
            connector.connectdb(CASSANDRA_HOST, CASSANDRA_PORT);
            CqlSession session = connector.getSession();
            String ks = CassandraConnector.KEYSPACE;
            PreparedStatement insertNews = session.prepare(
                "INSERT INTO " + ks + ".news (id, link, title, summary, source, publishedAt) VALUES (?,?,?,?,?,?)");
            PreparedStatement insertNewsByActor = session.prepare(
                "INSERT INTO " + ks + ".news_by_actor (idActor, publishedAt, newsId, title, link, source, role) VALUES (?,?,?,?,?,?,?)");
            PreparedStatement insertNewsByDay = session.prepare(
                "INSERT INTO " + ks + ".news_by_day (day, publishedAt, newsId, title, link, source, actors) VALUES (?,?,?,?,?,?,?)");

            loop = new CommitAfterWriteLoop("NewsMatcher", consumer, record -> {
                Article article = Article.fromJson(record.value());
                // Title and summary are matched separately, so a name can't be formed from
                // the last word of the title and the first word of the summary.
                Set<String> inTitle = index.match(article.title());
                Set<String> inSummary = index.match(article.summary());
                Map<String, Role> actors = RoleClassifier.classify(inTitle, inSummary, index);
                if (actors.isEmpty()) {
                    Metrics.counter("pipeline.news.articles", "outcome", "unmatched").increment();
                    log.debug("No actor in: {}", article.title());
                    return;
                }
                String publishedAt = article.publishedAt() != null ? article.publishedAt()
                        : Instant.ofEpochMilli(record.timestamp()).truncatedTo(ChronoUnit.SECONDS).toString();
                for (Map.Entry<String, Role> actor : actors.entrySet()) {
                    session.execute(insertNewsByActor.bind(actor.getKey(), publishedAt, article.id(),
                                                           article.title(), article.link(), article.source(),
                                                           actor.getValue().value()));
                }
                session.execute(insertNews.bind(article.id(), article.link(), article.title(),
                                                article.summary(), article.source(), publishedAt));
                // The cross-actor feed (ADR-0051): partitioned by the UTC day of publication.
                String day = publishedAt.matches("\\d{4}-\\d{2}-\\d{2}.*") ? publishedAt.substring(0, 10)
                        : Instant.ofEpochMilli(record.timestamp()).toString().substring(0, 10);
                session.execute(insertNewsByDay.bind(day, publishedAt, article.id(),
                                                     article.title(), article.link(), article.source(),
                                                     ActorRefs.encode(actors)));
                log.info("Matched {} actor(s) {} in: {}", actors.size(), actors, article.title());
                Metrics.counter("pipeline.news.articles", "outcome", "matched").increment();
                actors.values().forEach(r -> Metrics.counter("pipeline.news.links", "role", r.value()).increment());
                Set<String> dropped = new HashSet<>(inTitle);
                dropped.addAll(inSummary);
                dropped.removeAll(actors.keySet());
                if (!dropped.isEmpty()) {
                    Metrics.counter("pipeline.news.namesakes.dropped").increment(dropped.size());
                    log.info("Dropped namesake(s) {} in: {}", dropped, article.title());
                }
            }, e -> e instanceof DriverException, deadLetters, Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofSeconds(30));

            if (running) loop.run();
        } catch (WakeupException e) {
            // expected on shutdown()
        } finally {
            consumer.close();
            loader.stop();
            log.info("NewsMatcher stopped cleanly.");
        }
    }

    public static void main(String[] args) {
        MetricsServer.start("news-matcher");
        NewsMatcher matcher = new NewsMatcher();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutdown signal received — stopping NewsMatcher...");
            matcher.shutdown();
        }, "shutdown-hook"));
        matcher.run();
    }
}
