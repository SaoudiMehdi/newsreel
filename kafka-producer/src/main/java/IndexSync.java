import com.newsreel.common.config.UserAgent;
import com.newsreel.common.config.AppConfig;
import com.newsreel.common.config.ExclusionList;
import com.newsreel.common.contract.Topics;
import com.newsreel.common.model.Actor;
import index.ActorIndexParser;
import index.CreditsParser;
import index.ActorTopicSnapshot;
import index.IndexDelta;
import index.SparqlClient;
import index.WikidataActorQuery;
import index.WikidataCreditsQuery;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Builds the actor index from Wikidata and publishes it to ActorTopic (ADR-0032, via
 * QLever per ADR-0035). One query, one record per actor keyed by Wikidata id (ADR-0046); ActorTopic is
 * compacted, so Kafka keeps the latest version of every actor.
 *
 * Runs daily inside the producer process ({@link IndexScheduler}, ADR-0041), and once as a
 * one-shot at install time. Each run publishes only the delta (ADR-0042): it reads the index
 * already in ActorTopic, publishes the actors that are new or changed, and a tombstone for
 * each actor that left the index. If more than {@code index.maxRemovalPercent} (5%) would
 * leave at once, the removals are withheld as suspicious; additions and changes still go out.
 *
 * {@code --full} republishes every actor regardless (e.g. to rebuild a wiped Cassandra).
 * {@code --dry-run} fetches and parses only, without Kafka, and prints what would be published.
 * Exit code 0 on success, 1 on any failure (nothing is published from a bad response).
 */
public final class IndexSync {

    private static final Logger log = LoggerFactory.getLogger(IndexSync.class);

    private static final String ENDPOINT       = AppConfig.get("index.endpoint", "https://qlever.dev/api/wikidata");
    private static final int    MIN_SITELINKS  = AppConfig.getInt("index.minSitelinks", 5);
    private static final int    TIMEOUT_SECONDS = AppConfig.getInt("index.timeoutSeconds", 120);
    private static final int    MAX_REMOVAL_PERCENT = AppConfig.getInt("index.maxRemovalPercent", 5);
    private static final int    ONE_SHOT_ATTEMPTS = AppConfig.getInt("index.oneShotAttempts", 5);
    private static final String BROKER         = AppConfig.get("kafka.broker", "localhost:9092");
    private static final String USER_AGENT = UserAgent.of("IndexSync");

    /** What one sync published. */
    record Summary(int published, int removed, int unchanged, int removalsWithheld) {
        @Override
        public String toString() {
            return published + " new or changed, " + removed + " removed, " + unchanged + " unchanged"
                    + (removalsWithheld > 0 ? ", " + removalsWithheld + " removals withheld" : "");
        }
    }

    private IndexSync() {}

    public static void main(String[] args) {
        List<String> flags = List.of(args);
        try {
            if (flags.contains("--dry-run")) {
                report(fetch());
            } else {
                log.info("IndexSync done: {}", syncWithRetries(flags.contains("--full")));
            }
        } catch (Exception e) {
            log.error("IndexSync failed; nothing was published from this run: {}", e.toString());
            System.exit(1);
        }
    }

    /**
     * Fetches the index and publishes what changed since the index in ActorTopic (everything
     * with {@code full}). Nothing is published unless the whole response was valid.
     *
     * @throws Exception on any failure: an unreachable or rejected query, ActorTopic unreadable, or failed sends
     */
    static Summary sync(boolean full) throws Exception {
        // ADR-0075: a person who objected is left out, so the delta publishes their removal
        // (a tombstone) and keeps them out of every later sync
        Set<String> excluded = ExclusionList.fromConfig().current().actors();
        List<Actor> fresh = fetch().actors().stream().filter(a -> !excluded.contains(a.getId())).toList();
        if (!excluded.isEmpty()) log.info("{} people excluded at their request (exclusions file)", excluded.size());
        Map<String, Long> current = full ? Map.of() : readCurrentIndex();
        // People who objected and are still in the index: removed every time, whatever the guard
        // says, since the guard is for a broken query, not for removals someone asked for
        List<String> objected = current.keySet().stream().filter(excluded::contains).sorted().toList();
        if (full) {
            publish(fresh, objected);
            return new Summary(fresh.size(), objected.size(), 0, 0);
        }
        IndexDelta.Result delta = IndexDelta.compute(current, fresh, MAX_REMOVAL_PERCENT / 100.0);
        if (delta.removalsWithheld() > 0) {
            log.error("{} of {} actors would leave the index at once (limit {}%): withholding the removals as "
                    + "suspicious, except people who objected. Publishing additions and changes only. Check the "
                    + "query; if the removals are real, run IndexSync once with INDEX_MAXREMOVALPERCENT raised.",
                    delta.removalsWithheld(), current.size(), MAX_REMOVAL_PERCENT);
        }
        List<String> removals = new java.util.ArrayList<>(delta.removals());
        objected.stream().filter(id -> !removals.contains(id)).forEach(removals::add);
        publish(delta.upserts(), removals);
        return new Summary(delta.upserts().size(), removals.size(), delta.unchanged(), delta.removalsWithheld());
    }

    static Summary sync() throws Exception {
        return sync(false);
    }

    /**
     * The one-shot retries a busy QLever, which answers a slow query with a 429 or a cut-off
     * response under load (first launch, 2026-10-28): 2, 4, 8, then 16 minutes apart. Each
     * failed attempt published nothing, so a retry starts clean.
     */
    private static Summary syncWithRetries(boolean full) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                return sync(full);
            } catch (Exception e) {
                if (attempt >= ONE_SHOT_ATTEMPTS) throw e;
                long minutes = 1L << attempt;
                log.warn("IndexSync attempt {} of {} failed, nothing published; retrying in {} min: {}",
                        attempt, ONE_SHOT_ATTEMPTS, minutes, e.toString());
                Thread.sleep(Duration.ofMinutes(minutes));
            }
        }
    }

    private static ActorIndexParser.Result fetch() throws Exception {
        log.info("Querying {} (minSitelinks={})", ENDPOINT, MIN_SITELINKS);
        long start = System.nanoTime();
        SparqlClient client = new SparqlClient(URI.create(ENDPOINT), USER_AGENT, Duration.ofSeconds(TIMEOUT_SECONDS));
        ActorIndexParser.Result index;
        // Streamed: the ~80k-row answer is never held whole in memory.
        try (InputStream body = client.selectStream(WikidataActorQuery.build(MIN_SITELINKS))) {
            index = ActorIndexParser.parse(body);
        }
        log.info("Fetched {} rows in {} s: {} actors, {} skipped (invalid or duplicate), {} not actors (ADR-0074)",
                index.rows(), (System.nanoTime() - start) / 1_000_000_000, index.actors().size(), index.skipped(),
                index.notActing());
        if (index.actors().isEmpty()) {
            throw new IllegalStateException("Query returned no actors; refusing to treat that as an index");
        }
        // ADR-0080: what each actor is known for, and their awards. Both or nothing: a failed
        // query fails the sync, so an actor is never published without the credits it had.
        long creditsStart = System.nanoTime();
        // ADR-0084: what ranks them, so a cameo or an honour doesn't come first
        Map<String, Set<String>> cited = items(client, WikidataCreditsQuery.citedWorks(MIN_SITELINKS));
        Map<String, Set<String>> notable = items(client, WikidataCreditsQuery.notableWorks(MIN_SITELINKS));
        Map<String, Set<String>> forWork = items(client, WikidataCreditsQuery.awardsForWork(MIN_SITELINKS));
        Map<String, String> knownFor;
        try (InputStream body = client.selectStream(WikidataCreditsQuery.knownFor(MIN_SITELINKS))) {
            knownFor = CreditsParser.knownFor(body, cited, notable);
        }
        Map<String, String> awards;
        try (InputStream body = client.selectStream(WikidataCreditsQuery.awards(MIN_SITELINKS))) {
            awards = CreditsParser.awards(body, forWork);
        }
        for (Actor actor : index.actors()) {
            actor.withCredits(knownFor.get(actor.getId()), awards.get(actor.getId()));
        }
        log.info("Credits in {} s: works for {} actors, awards for {}",
                (System.nanoTime() - creditsStart) / 1_000_000_000,
                index.actors().stream().filter(a -> a.getKnownFor() != null).count(),
                index.actors().stream().filter(a -> a.getAwards() != null).count());
        return index;
    }

    /** Runs one of the credits' ranking queries: actor id → item ids (ADR-0084). */
    private static Map<String, Set<String>> items(SparqlClient client, String query) throws Exception {
        try (InputStream body = client.selectStream(query)) {
            return CreditsParser.itemsPerActor(body);
        }
    }

    /** The index already in ActorTopic: a fingerprint per actor id (empty on a fresh install). */
    private static Map<String, Long> readCurrentIndex() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, BROKER);
        props.put(ConsumerConfig.CLIENT_ID_CONFIG, "IndexSync-snapshot");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        long start = System.nanoTime();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            Map<String, Long> current = ActorTopicSnapshot.read(consumer, Topics.actor(), Duration.ofSeconds(TIMEOUT_SECONDS));
            log.info("Read the current index from {}: {} actors in {} ms", Topics.actor(), current.size(),
                    (System.nanoTime() - start) / 1_000_000);
            return current;
        }
    }

    private static void publish(List<Actor> upserts, List<String> removals) throws InterruptedException {
        String topic = Topics.actor();
        AtomicInteger failed = new AtomicInteger();
        try (Producer<String, String> producer = KafkaProducers.create("IndexSync")) {
            for (Actor actor : upserts) {
                producer.send(new ProducerRecord<>(topic, actor.getId(), actor.toJson()), (metadata, e) -> {
                    if (e != null && failed.getAndIncrement() < 10) {
                        log.error("Failed to publish actor {}: {}", actor.getId(), e.getMessage());
                    }
                });
            }
            // A tombstone (null value): compaction drops the actor, and the consumers delete it.
            for (String id : removals) {
                producer.send(new ProducerRecord<>(topic, id, null), (metadata, e) -> {
                    if (e != null && failed.getAndIncrement() < 10) {
                        log.error("Failed to publish the removal of {}: {}", id, e.getMessage());
                    }
                });
            }
            producer.flush();
        }
        int total = upserts.size() + removals.size();
        if (failed.get() > 0) {
            throw new IllegalStateException(failed.get() + " of " + total + " records failed to publish");
        }
        log.info("Published {} actors and {} removals to {}", upserts.size(), removals.size(), topic);
    }

    private static void report(ActorIndexParser.Result index) {
        List<Actor> actors = index.actors();
        long withTmdb = actors.stream().filter(a -> a.getTmdbId() != null).count();
        long deceased = actors.stream().filter(a -> a.getDeathDate() != null).count();
        System.out.printf("Dry run: %d actors (%d rows, %d skipped, %d not actors), %d with a TMDB id, %d deceased%n",
                actors.size(), index.rows(), index.skipped(), index.notActing(), withTmdb, deceased);
        actors.stream()
                .sorted((a, b) -> Integer.compare(b.getSitelinks(), a.getSitelinks()))
                .limit(5)
                .forEach(a -> System.out.println("  " + a.toJson()));
    }
}
