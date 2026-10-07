import com.newsreel.common.config.AppConfig;
import io.micrometer.core.instrument.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Refreshes the actor index once a day inside the producer process (ADR-0041): runs
 * {@link IndexSync#sync()} at {@code index.syncTimeUtc} (default 04:00 UTC).
 *
 * - It doesn't run at start-up: the one-shot {@code index-sync} job builds the first index.
 * - A failed run (QLever unreachable, a rejected answer, Kafka errors) is retried after
 *   {@code index.retryMinutes} (default 60), up to {@code index.retries} times (default 3),
 *   then waits for the next day. The index already in ActorTopic stays in use meanwhile.
 * - {@code index.schedule=false} turns it off, e.g. when a host cron runs IndexSync instead.
 */
public final class IndexScheduler implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(IndexScheduler.class);

    /** Waits up to a duration; returns true if the scheduler was stopped meanwhile. */
    interface Waiter {
        boolean await(Duration duration) throws InterruptedException;
    }

    private final Callable<?> task;
    private final Clock clock;
    private final Waiter waiter;
    private final LocalTime timeUtc;
    private final Duration retryDelay;
    private final int retries;
    private final CountDownLatch stopped = new CountDownLatch(1);

    /** Refresh attempts by outcome: success, retry (will try again), gave_up (all retries failed). ADR-0045. */
    static final String REFRESHES = "pipeline.index.refreshes";
    /**
     * Epoch seconds of the last successful refresh; 0 until the first one. One per JVM: a gauge
     * keeps the first object registered under its name, and only weakly, so a per-instance
     * value would be ignored by every later scheduler (and could be garbage collected).
     */
    private static final AtomicLong lastSuccessEpochSeconds =
            Metrics.gauge("pipeline.index.last.success.seconds", new AtomicLong(), AtomicLong::get);

    IndexScheduler(Callable<?> task, Clock clock, Waiter waiter, LocalTime timeUtc, Duration retryDelay, int retries) {
        this.task = task;
        this.clock = clock;
        this.waiter = waiter != null ? waiter : d -> stopped.await(d.toMillis(), TimeUnit.MILLISECONDS);
        this.timeUtc = timeUtc;
        this.retryDelay = retryDelay;
        this.retries = retries;
        // Created at 0 so the first gave_up is an increase Prometheus can alert on.
        for (String outcome : new String[]{"success", "retry", "gave_up"}) {
            Metrics.counter(REFRESHES, "outcome", outcome);
        }
    }

    /** The production scheduler: IndexSync, the system clock, settings from config. */
    static IndexScheduler fromConfig() {
        return new IndexScheduler(IndexSync::sync, Clock.systemUTC(), null,
                LocalTime.parse(AppConfig.get("index.syncTimeUtc", "04:00")),
                Duration.ofMinutes(AppConfig.getInt("index.retryMinutes", 60)),
                AppConfig.getInt("index.retries", 3));
    }

    static boolean enabled() {
        return !"false".equalsIgnoreCase(AppConfig.get("index.schedule", "true").trim());
    }

    public void shutdown() {
        stopped.countDown();
    }

    @Override
    public void run() {
        log.info("IndexScheduler starting: daily at {} UTC, up to {} retries {} min apart",
                timeUtc, retries, retryDelay.toMinutes());
        try {
            while (true) {
                Duration untilNext = untilNext(ZonedDateTime.now(clock), timeUtc);
                log.info("Next actor-index refresh in {} h {} min", untilNext.toHours(), untilNext.toMinutesPart());
                if (waiter.await(untilNext)) break;
                if (!runWithRetries()) break;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        log.info("IndexScheduler stopped.");
    }

    /** @return false if stopped while waiting to retry */
    boolean runWithRetries() throws InterruptedException {
        for (int attempt = 0; attempt <= retries; attempt++) {
            try {
                Object result = task.call();
                Metrics.counter(REFRESHES, "outcome", "success").increment();
                lastSuccessEpochSeconds.set(System.currentTimeMillis() / 1000);
                log.info("Daily actor-index refresh done: {}", result);
                return true;
            } catch (Exception e) {
                if (attempt == retries) {
                    Metrics.counter(REFRESHES, "outcome", "gave_up").increment();
                    log.error("Actor-index refresh failed {} times, last: {}. Keeping the current index until tomorrow.",
                            retries + 1, e.toString());
                    return true;
                }
                Metrics.counter(REFRESHES, "outcome", "retry").increment();
                log.warn("Actor-index refresh failed ({}); retrying in {} min", e.toString(), retryDelay.toMinutes());
                if (waiter.await(retryDelay)) return false;
            }
        }
        return true;
    }

    /** Time from {@code now} to the next {@code timeUtc}: later today, or tomorrow if it has passed. */
    static Duration untilNext(ZonedDateTime now, LocalTime timeUtc) {
        ZonedDateTime utc = now.withZoneSameInstant(ZoneOffset.UTC);
        ZonedDateTime next = utc.toLocalDate().atTime(timeUtc).atZone(ZoneOffset.UTC);
        if (!next.isAfter(utc)) next = next.plusDays(1);
        return Duration.between(utc, next);
    }
}
