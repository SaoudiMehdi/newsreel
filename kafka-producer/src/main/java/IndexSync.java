import com.imdb.common.config.AppConfig;
import com.imdb.common.contract.Topics;
import com.imdb.common.model.Actor;
import index.ActorIndexParser;
import index.SparqlClient;
import index.WikidataActorQuery;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Builds the actor index from Wikidata and publishes it to ActorTopic (ADR-0032, via
 * QLever per ADR-0035). One query, one record per actor keyed by IMDb id; ActorTopic is
 * compacted, so Kafka keeps the latest version of every actor.
 *
 * Runs daily inside the producer process ({@link IndexScheduler}, ADR-0041), and once as a
 * one-shot at install time. Every run republishes every actor: records are upserts
 * downstream, so re-running is idempotent. Actors that drop out of the index (e.g. fall under the
 * sitelinks threshold) are not deleted.
 *
 * {@code --dry-run} fetches and parses only, without Kafka, and prints what would be published.
 * Exit code 0 on success, 1 on any failure (nothing is published from a bad response).
 */
public final class IndexSync {

    private static final Logger log = LoggerFactory.getLogger(IndexSync.class);

    private static final String ENDPOINT       = AppConfig.get("index.endpoint", "https://qlever.dev/api/wikidata");
    private static final int    MIN_SITELINKS  = AppConfig.getInt("index.minSitelinks", 5);
    private static final int    TIMEOUT_SECONDS = AppConfig.getInt("index.timeoutSeconds", 120);
    private static final String USER_AGENT =
            "imdb-streaming-pipeline IndexSync (personal, non-commercial; https://github.com/SaoudiMehdi/imdb-streaming-pipeline)";

    private IndexSync() {}

    public static void main(String[] args) {
        boolean dryRun = List.of(args).contains("--dry-run");
        try {
            if (dryRun) {
                report(fetch());
            } else {
                sync();
            }
        } catch (Exception e) {
            log.error("IndexSync failed; nothing was published from this run: {}", e.toString());
            System.exit(1);
        }
    }

    /**
     * Fetches the index and publishes it to ActorTopic. Nothing is published unless the whole
     * response was valid.
     *
     * @return the number of actors published
     * @throws Exception on any failure: an unreachable or rejected query, or failed sends
     */
    static int sync() throws Exception {
        List<Actor> actors = fetch().actors();
        publish(actors);
        return actors.size();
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
        log.info("Fetched {} rows in {} s: {} actors, {} skipped (invalid or duplicate IMDb id)",
                index.rows(), (System.nanoTime() - start) / 1_000_000_000, index.actors().size(), index.skipped());
        if (index.actors().isEmpty()) {
            throw new IllegalStateException("Query returned no actors; refusing to treat that as an index");
        }
        return index;
    }

    private static void publish(List<Actor> actors) throws InterruptedException {
        String topic = Topics.actor();
        AtomicInteger failed = new AtomicInteger();
        try (Producer<String, String> producer = KafkaProducers.create("IndexSync")) {
            for (Actor actor : actors) {
                producer.send(new ProducerRecord<>(topic, actor.getId(), actor.toJson()), (metadata, e) -> {
                    if (e != null && failed.getAndIncrement() < 10) {
                        log.error("Failed to publish actor {}: {}", actor.getId(), e.getMessage());
                    }
                });
            }
            producer.flush();
        }
        if (failed.get() > 0) {
            throw new IllegalStateException(failed.get() + " of " + actors.size() + " actors failed to publish");
        }
        log.info("Published {} actors to {}", actors.size(), topic);
    }

    private static void report(ActorIndexParser.Result index) {
        List<Actor> actors = index.actors();
        long withTmdb = actors.stream().filter(a -> a.getTmdbId() != null).count();
        long deceased = actors.stream().filter(a -> a.getDeathDate() != null).count();
        System.out.printf("Dry run: %d actors (%d rows, %d skipped), %d with a TMDB id, %d deceased%n",
                actors.size(), index.rows(), index.skipped(), withTmdb, deceased);
        actors.stream()
                .sorted((a, b) -> Integer.compare(b.getSitelinks(), a.getSitelinks()))
                .limit(5)
                .forEach(a -> System.out.println("  " + a.toJson()));
    }
}
