package readapi.infrastructure.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import readapi.domain.service.ActorSearchService;

/**
 * Rebuilds the in-memory search index (ADR-0050): once right after startup, then every
 * {@code search.refresh-interval} (default 15 minutes; SEARCH_REFRESHINTERVAL). New and
 * removed actors appear within minutes, and a fresh install, whose actors are still loading
 * at startup, is fully searchable soon after. A rebuild re-reads ~83k names: seconds.
 * Runs on Spring's scheduler thread, so startup never waits on Cassandra; until the first
 * build, searches find nothing. A failed refresh keeps the previous index.
 */
@Configuration
@EnableScheduling
class SearchIndexRefresher {

    private static final Logger log = LoggerFactory.getLogger(SearchIndexRefresher.class);

    private final ActorSearchService search;

    SearchIndexRefresher(ActorSearchService search) {
        this.search = search;
    }

    @Scheduled(initialDelay = 0, fixedDelayString = "${search.refresh-interval:PT15M}")
    void refresh() {
        long start = System.nanoTime();
        try {
            search.refresh();
            log.info("Search index rebuilt: {} actors in {} ms", search.size(), (System.nanoTime() - start) / 1_000_000);
        } catch (RuntimeException e) {
            log.warn("Search index refresh failed, keeping the previous one ({} actors): {}", search.size(), e.toString());
        }
    }
}
