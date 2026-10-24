import cassandra.BirthdayKey;
import cassandra.CassandraConnector;
import com.newsreel.common.config.AppConfig;
import com.newsreel.common.config.ExclusionList;
import com.newsreel.common.contract.Topics;
import com.newsreel.common.lifecycle.FailFast;
import com.newsreel.common.metrics.MetricsServer;
import com.newsreel.common.model.Actor;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.DriverException;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Row;
import consumer.CommitAfterWriteLoop;
import consumer.KafkaDeadLetters;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.binder.kafka.KafkaClientMetrics;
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
 *
 * ActorTopic is fed by the Wikidata IndexSync (ADR-0032), keyed by Wikidata id (ADR-0046).
 * Each record writes only the fields it carries into {@code actors} (unset columns aren't
 * written, so a record without e.g. a tmdbId doesn't erase one). Records with sitelinks are
 * also written to {@code actors_by_birthday}, where a changed sitelinks count or corrected birth date means
 * a new key, so the previous row is deleted first (see {@link BirthdayKey}).
 *
 * A tombstone (null value) means the actor left the index (ADR-0042): its birthday row and
 * its {@code actors} row are deleted. Its past news is kept, except for a person in the
 * exclusions file (ADR-0075): their news links are deleted too, and any record about them
 * is treated as a tombstone.
 */
public class ActorConsumer implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(ActorConsumer.class);

    private static final String TOPIC          = Topics.actor();
    private static final String BROKER         = AppConfig.get("kafka.broker",                "localhost:9092");
    private static final String GROUP_ID       = AppConfig.get("kafka.consumer.group.actor",  "newsreel-actor-consumer");
    private static final String CASSANDRA_HOST = AppConfig.get("cassandra.host",              "localhost");
    private static final int    CASSANDRA_PORT = AppConfig.getInt("cassandra.port",           9042);
    private static final ExclusionList EXCLUSIONS = ExclusionList.fromConfig();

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
        new KafkaClientMetrics(consumer).bindTo(Metrics.globalRegistry); // consumer lag (ADR-0045)

        try (CassandraConnector connector = new CassandraConnector();
             KafkaDeadLetters deadLetters = new KafkaDeadLetters(BROKER, Topics.deadLetter())) {
            connector.connectdb(CASSANDRA_HOST, CASSANDRA_PORT);

            CqlSession session = connector.getSession();
            String ks = CassandraConnector.KEYSPACE;
            PreparedStatement upsertActor = session.prepare(
                "INSERT INTO " + ks + ".actors (idActor, name, birthDate, " +
                "imdbId, deathDate, sitelinks, tmdbId, description, image, knownFor, awards) VALUES (?,?,?,?,?,?,?,?,?,?,?)");
            PreparedStatement previousActor = session.prepare(
                "SELECT birthDate, sitelinks FROM " + ks + ".actors WHERE idActor = ?");
            PreparedStatement insertBirthday = session.prepare(
                "INSERT INTO " + ks + ".actors_by_birthday (monthDay, sitelinks, idActor, name, birthDate, deathDate, description, image) " +
                "VALUES (?,?,?,?,?,?,?,?)");
            PreparedStatement deleteBirthday = session.prepare(
                "DELETE FROM " + ks + ".actors_by_birthday WHERE monthDay = ? AND sitelinks = ? AND idActor = ?");
            PreparedStatement deleteActor = session.prepare(
                "DELETE FROM " + ks + ".actors WHERE idActor = ?");

            PreparedStatement deleteNewsByActor = session.prepare(
                "DELETE FROM " + ks + ".news_by_actor WHERE idActor = ?");

            loop = new CommitAfterWriteLoop("ActorConsumer", consumer, record -> {
                // ADR-0075: a person who objected is removed whatever the record says, so a
                // replay of an old record can't write them back
                boolean excluded = record.key() != null && EXCLUSIONS.current().actors().contains(record.key());
                if (record.value() == null || excluded) {
                    // Tombstone: the actor left the index (ADR-0042). Delete the birthday row
                    // first and the actors row last, so a crash midway replays and still finds
                    // the birthday key. Their news in news_by_actor is kept as history, except
                    // for a person who objected: their links go too.
                    if (record.key() == null) return;
                    if (excluded) session.execute(deleteNewsByActor.bind(record.key()));
                    Row previous = session.execute(previousActor.bind(record.key())).one();
                    if (previous != null) {
                        BirthdayKey key = BirthdayKey.of(record.key(), previous.getString("birthDate"),
                                parseIntOrNull(previous.getString("sitelinks")));
                        if (key != null) {
                            session.execute(deleteBirthday.bind(key.monthDay(), key.sitelinks(), key.idActor()));
                        }
                        session.execute(deleteActor.bind(record.key()));
                    }
                    Metrics.counter("pipeline.actors.removed").increment();
                    log.info(excluded ? "Actor removed at their request, with their news links: {}"
                                      : "Actor removed from the index: {}", record.key());
                    return;
                }
                Actor actor = Actor.fromJson(record.value());

                // Write order matters for replays: actors is updated LAST, so a crash midway
                // leaves the previous values in place and the replay still finds (and deletes)
                // the stale birthday row.
                Row previous = session.execute(previousActor.bind(actor.getId())).one();
                BirthdayKey before = previous == null ? null
                        : BirthdayKey.of(actor.getId(), previous.getString("birthDate"), parseIntOrNull(previous.getString("sitelinks")));
                BirthdayKey after = BirthdayKey.of(actor.getId(), actor.getBirthDate(), actor.getSitelinks());

                BirthdayKey stale = BirthdayKey.stale(before, after);
                if (stale != null) {
                    session.execute(deleteBirthday.bind(stale.monthDay(), stale.sitelinks(), stale.idActor()));
                }
                if (after != null) {
                    session.execute(insertBirthday.bind(after.monthDay(), after.sitelinks(), after.idActor(),
                                                        actor.getName(), actor.getBirthDate(), actor.getDeathDate(),
                                                        actor.getDescription(), actor.getImage()));
                }

                session.execute(upsertOf(upsertActor, actor)); // only the fields the record carries

                Metrics.counter("pipeline.actors.upserted").increment();
                log.debug("Actor upserted: {} (partition={} offset={})", actor.getId(), record.partition(), record.offset());
            }, e -> e instanceof DriverException, deadLetters, Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofSeconds(30));

            if (running) loop.run();
        } catch (WakeupException e) {
            // expected on shutdown()
        } finally {
            consumer.close();
            log.info("ActorConsumer stopped cleanly.");
        }
    }

    /**
     * The {@code actors} upsert with only the fields this record carries bound. Unset variables
     * aren't written, so an optional field missing from the record doesn't erase a stored value
     * (binding null would delete it).
     */
    static BoundStatement upsertOf(PreparedStatement upsertActor, Actor actor) {
        BoundStatement upsert = upsertActor.bind();
        upsert = setIfPresent(upsert, 0, actor.getId());
        upsert = setIfPresent(upsert, 1, actor.getName());
        upsert = setIfPresent(upsert, 2, actor.getBirthDate());
        upsert = setIfPresent(upsert, 3, actor.getImdbId());
        upsert = setIfPresent(upsert, 4, actor.getDeathDate());
        upsert = setIfPresent(upsert, 5, actor.getSitelinks() == null ? null : actor.getSitelinks().toString());
        upsert = setIfPresent(upsert, 6, actor.getTmdbId());
        upsert = setIfPresent(upsert, 7, actor.getDescription());
        upsert = setIfPresent(upsert, 8, actor.getImage());
        upsert = setIfPresent(upsert, 9, actor.getKnownFor());
        upsert = setIfPresent(upsert, 10, actor.getAwards());
        return upsert;
    }

    /**
     * Driver 4.x statements are immutable: {@code setString} returns a new statement, which
     * the caller must keep. Ignoring the result would silently bind nothing.
     */
    private static BoundStatement setIfPresent(BoundStatement statement, int index, String value) {
        return value == null ? statement : statement.setString(index, value);
    }

    private static Integer parseIntOrNull(String value) {
        if (value == null) return null;
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static void main(String[] args) {
        FailFast.install(); // a dead thread exits the JVM, so Docker restarts it (ADR-0082)
        MetricsServer.start("actor-consumer");
        ActorConsumer actorConsumer = new ActorConsumer();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutdown signal received — stopping ActorConsumer...");
            actorConsumer.shutdown();
        }, "shutdown-hook"));
        actorConsumer.run();
    }
}
