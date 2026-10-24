import com.newsreel.common.lifecycle.FailFast;
import com.newsreel.common.metrics.MetricsServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Long-running producer entry point. Runs until the JVM is stopped:
 *
 * - {@link FeedPoller}: polls the RSS feeds into NewsTopic every few minutes (ADR-0033).
 * - {@link IndexScheduler}: refreshes the actor index daily (ADR-0041), unless
 *   {@code index.schedule=false}. The first index comes from the one-shot {@code IndexSync}.
 */
public class ProducerApplication {

    private static final Logger log = LoggerFactory.getLogger(ProducerApplication.class);

    public static void main(String[] args) {
        FailFast.install(); // a dead thread exits the JVM, so Docker restarts it (ADR-0082)
        MetricsServer.start("producer"); // feed and daily-refresh metrics on :9404/metrics (ADR-0045)
        FeedPoller poller = new FeedPoller(false, false);
        IndexScheduler scheduler = IndexScheduler.enabled() ? IndexScheduler.fromConfig() : null;
        if (scheduler == null) log.info("Daily actor-index refresh disabled (index.schedule=false)");

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutdown signal received — stopping producer...");
            poller.shutdown();
            if (scheduler != null) scheduler.shutdown();
        }, "shutdown-hook"));

        Thread pollerThread = new Thread(poller, "feed-poller");
        pollerThread.start();
        Thread schedulerThread = null;
        if (scheduler != null) {
            schedulerThread = new Thread(scheduler, "index-scheduler");
            schedulerThread.start();
        }
        try {
            pollerThread.join();
            if (schedulerThread != null) schedulerThread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
