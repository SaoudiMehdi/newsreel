import com.newsreel.common.config.UserAgent;
import com.newsreel.common.config.AppConfig;
import com.newsreel.common.contract.Topics;
import com.newsreel.common.model.Article;
import feed.FeedFetcher;
import feed.FeedParser;
import feed.SeenArticles;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Tags;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Polls entertainment RSS/Atom feeds and publishes each new article to NewsTopic, keyed by
 * a hash of its link (ADR-0033). Replaces NewsProducer: no API key, no per-actor calls, no
 * in-memory schedule. Matching articles to actors happens downstream, in NewsMatcher.
 *
 * {@code --once} polls every feed a single time; {@code --dry-run} prints instead of
 * publishing (no Kafka). Both together make a quick check of the feed list.
 */
public final class FeedPoller implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(FeedPoller.class);

    private static final String DEFAULT_FEEDS = String.join(",",
            "https://variety.com/feed/",
            "https://deadline.com/feed/",
            "https://www.hollywoodreporter.com/feed/",
            "https://www.indiewire.com/feed/",
            "https://collider.com/feed/",
            "https://screenrant.com/feed/",
            "https://feeds.bbci.co.uk/news/entertainment_and_arts/rss.xml");
    /**
     * Publishers who ask for a credit other than their feed's host (ADR-0083): the BBC requires
     * "BBC News" or "bbc.co.uk/news" wherever its feed content appears.
     */
    private static final Map<String, String> NAMES = Map.of("feeds.bbci.co.uk", "bbc.co.uk/news");
    private static final String USER_AGENT = UserAgent.of("FeedPoller");

    private final List<String> feeds = Arrays.stream(AppConfig.get("news.feeds", DEFAULT_FEEDS).split(","))
            .map(String::trim).filter(s -> !s.isEmpty()).toList();
    private final Duration interval = Duration.ofMinutes(AppConfig.getInt("news.pollMinutes", 5));
    private final FeedFetcher fetcher = new FeedFetcher(USER_AGENT, Duration.ofSeconds(30));
    private final SeenArticles seen = new SeenArticles(20_000);
    private final CountDownLatch stopped = new CountDownLatch(1);
    /**
     * Epoch seconds of each feed's last successful fetch, exposed as a gauge (ADR-0045). One per
     * JVM: a gauge keeps the first object registered under its name and tags, only weakly.
     */
    private static final Map<String, AtomicLong> lastSuccess = new ConcurrentHashMap<>();

    private static AtomicLong feedLastSuccess(String feed) {
        return lastSuccess.computeIfAbsent(feed, f -> Metrics.gauge("pipeline.feed.last.success.seconds",
                Tags.of("feed", f), new AtomicLong(), AtomicLong::get));
    }

    private final boolean once;
    private final boolean dryRun;

    FeedPoller(boolean once, boolean dryRun) {
        this.once = once;
        this.dryRun = dryRun;
        // Created at 0 per feed so a feed's first failure is an increase Prometheus can see.
        for (String url : feeds) {
            Metrics.counter("pipeline.feed.failures", "feed", sourceName(url));
        }
    }

    /** The name a feed's stories are shown under: its host without "www.", or the credit it asks for. */
    static String sourceName(String url) {
        String host = URI.create(url).getHost().replaceFirst("^www\\.", "");
        return NAMES.getOrDefault(host, host);
    }

    public void shutdown() {
        stopped.countDown();
    }

    @Override
    public void run() {
        log.info("FeedPoller starting: {} feeds, every {} min{}", feeds.size(), interval.toMinutes(), dryRun ? " (dry run)" : "");
        try (Producer<String, String> producer = dryRun ? null : KafkaProducers.create("FeedPoller")) {
            do {
                pollAll(producer);
                if (producer != null) producer.flush();
            } while (!once && !stopped.await(interval.toMillis(), TimeUnit.MILLISECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        log.info("FeedPoller stopped cleanly.");
    }

    private void pollAll(Producer<String, String> producer) {
        String topic = Topics.news();
        int published = 0;
        for (String url : feeds) {
            String source = sourceName(url);
            try {
                Optional<byte[]> body = fetcher.fetch(url);
                if (body.isEmpty()) {
                    // A 304 is a successful read: the feed answered, with nothing new. Not
                    // counting it made a quiet feed look stale (IndieWire overnight, 2026-10-29).
                    feedLastSuccess(source).set(System.currentTimeMillis() / 1000);
                    log.debug("{}: not modified", source);
                    continue;
                }
                List<Article> articles = FeedParser.parse(source, body.get(), Instant.now());
                int fresh = 0;
                for (Article article : articles) {
                    if (!seen.markNew(article.id())) continue;
                    fresh++;
                    if (producer == null) {
                        System.out.printf("[%s] %s | %s%n", source, article.publishedAt(), article.title());
                    } else {
                        producer.send(new ProducerRecord<>(topic, article.id(), article.toJson()), (meta, e) -> {
                            if (e != null) log.error("Failed to publish article {}: {}", article.link(), e.getMessage());
                        });
                    }
                }
                published += fresh;
                Metrics.counter("pipeline.feed.articles.published", "feed", source).increment(fresh);
                feedLastSuccess(source).set(System.currentTimeMillis() / 1000);
                log.info("{}: {} items, {} new", source, articles.size(), fresh);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                // One broken or blocked feed must not stop the others.
                Metrics.counter("pipeline.feed.failures", "feed", source).increment();
                log.warn("{}: skipped this round ({})", source, e.toString());
            }
        }
        log.info("Poll complete: {} new articles{}", published, producer == null ? "" : " published to " + topic);
    }

    public static void main(String[] args) {
        List<String> flags = List.of(args);
        FeedPoller poller = new FeedPoller(flags.contains("--once"), flags.contains("--dry-run"));
        Runtime.getRuntime().addShutdownHook(new Thread(poller::shutdown, "shutdown-hook"));
        poller.run();
    }
}
