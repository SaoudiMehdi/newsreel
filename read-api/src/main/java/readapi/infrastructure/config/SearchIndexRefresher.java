package readapi.infrastructure.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;
import readapi.domain.service.ActorSearchService;

import java.time.Duration;
import java.time.Instant;

/**
 * Rebuilds the in-memory search index (ADR-0050): once the application is ready, then every
 * {@code search.refresh-interval} (default 15 minutes; SEARCH_REFRESHINTERVAL). New and
 * removed actors appear within minutes. A rebuild re-reads ~83k names: seconds.
 *
 * While the actors are still loading (a fresh install, whose index starts empty), it
 * rebuilds every minute instead: the index is empty, or grew by more than 1% since the
 * previous build. The news feed takes names and photos from this index (ADR-0070), so
 * otherwise a first start shows the news without them for up to 15 minutes. Once a
 * rebuild finds it stable, the normal interval resumes; a daily sync adds far less than 1%.
 *
 * Each rebuild schedules the next one when it ends, so two never overlap. (A Spring
 * {@code Trigger} doesn't guarantee that: with virtual threads, the scheduler asks for the
 * next time before the run ends, and a slow first scan started hundreds of rebuilds.)
 * Runs on Spring's scheduler, so startup never waits on Cassandra; until the first build,
 * searches find nothing. A failed refresh keeps the previous index, and is retried after a
 * minute while there is none.
 */
@Configuration
@EnableScheduling
class SearchIndexRefresher {

    static final Duration WHILE_LOADING = Duration.ofMinutes(1);

    private static final Logger log = LoggerFactory.getLogger(SearchIndexRefresher.class);

    private final ActorSearchService search;
    private final TaskScheduler scheduler;
    private final Duration interval;

    SearchIndexRefresher(ActorSearchService search, TaskScheduler scheduler,
            @Value("${search.refresh-interval:PT15M}") Duration interval) {
        this.search = search;
        this.scheduler = scheduler;
        this.interval = interval;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        scheduler.schedule(this::refresh, Instant.now());
    }

    void refresh() {
        long start = System.nanoTime();
        int before = search.size();
        Duration next = interval;
        try {
            search.refresh();
            next = nextDelay(before, search.size(), interval);
            log.info("Search index rebuilt: {} actors in {} ms; next in {}",
                    search.size(), (System.nanoTime() - start) / 1_000_000, next);
        } catch (RuntimeException e) {
            next = nextDelay(search.size(), search.size(), interval);
            log.warn("Search index refresh failed, keeping the previous one ({} actors), retrying in {}: {}",
                    search.size(), next, e.toString());
        } finally {
            scheduler.schedule(this::refresh, Instant.now().plus(next));
        }
    }

    /** One minute while the index is empty or grew by more than 1%; the normal interval otherwise. */
    static Duration nextDelay(int before, int after, Duration interval) {
        boolean loading = after == 0 || after - before > before / 100;
        return loading && WHILE_LOADING.compareTo(interval) < 0 ? WHILE_LOADING : interval;
    }
}
