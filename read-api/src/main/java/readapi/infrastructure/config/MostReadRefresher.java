package readapi.infrastructure.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import readapi.domain.service.MostReadService;

import java.time.Duration;
import java.time.Instant;

/**
 * Rebuilds Wikipedia's most-read list (ADR-0080) on Spring's scheduler: once at startup, then
 * every hour, so no request ever waits for Wikimedia. Until a refresh succeeds, it retries
 * every {@link #RETRY}; the list is then empty and the site leaves the section out.
 */
@Configuration
class MostReadRefresher {

    static final Duration INTERVAL = Duration.ofHours(1);
    static final Duration RETRY = Duration.ofMinutes(10);

    private static final Logger log = LoggerFactory.getLogger(MostReadRefresher.class);

    private final MostReadService mostRead;
    private final TaskScheduler scheduler;

    MostReadRefresher(MostReadService mostRead, TaskScheduler scheduler) {
        this.mostRead = mostRead;
        this.scheduler = scheduler;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        scheduler.schedule(this::refresh, Instant.now());
    }

    void refresh() {
        Duration next = INTERVAL;
        try {
            int articles = mostRead.refresh();
            if (articles == 0) {
                next = RETRY;
                log.warn("Wikipedia's most read unavailable, keeping the last list; retrying in {}", next);
            } else {
                log.info("Wikipedia's most read rebuilt: {} articles with a Wikidata item; next in {}", articles, next);
            }
        } catch (RuntimeException e) {
            next = RETRY;
            log.warn("Wikipedia's most read failed, keeping the last list; retrying in {}: {}", next, e.toString());
        } finally {
            scheduler.schedule(this::refresh, Instant.now().plus(next));
        }
    }
}
