import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Long-running producer entry point: runs {@link FeedPoller} (ADR-0033) until the JVM is
 * stopped. The actor index is a separate, scheduled job: {@code IndexSync}.
 */
public class ProducerApplication {

    private static final Logger log = LoggerFactory.getLogger(ProducerApplication.class);

    public static void main(String[] args) {
        FeedPoller poller = new FeedPoller(false, false);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutdown signal received — stopping producer...");
            poller.shutdown();
        }, "shutdown-hook"));

        Thread thread = new Thread(poller, "feed-poller");
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
