package readapi.infrastructure.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static readapi.infrastructure.config.SearchIndexRefresher.WHILE_LOADING;
import static readapi.infrastructure.config.SearchIndexRefresher.nextDelay;

/** Every minute while the actors are loading, the normal interval once the index is stable. */
class SearchIndexRefresherTest {

    private static final Duration NORMAL = Duration.ofMinutes(15);

    @Test
    void everyMinuteWhileTheIndexIsEmpty() {
        // Before the first build, or Cassandra still starting: nothing to search yet.
        assertEquals(WHILE_LOADING, nextDelay(0, 0, NORMAL));
    }

    @Test
    void everyMinuteWhileAFirstLoadIsGrowingTheIndex() {
        assertEquals(WHILE_LOADING, nextDelay(0, 301, NORMAL));
        assertEquals(WHILE_LOADING, nextDelay(301, 25_290, NORMAL));
        assertEquals(WHILE_LOADING, nextDelay(49_718, 58_000, NORMAL));
    }

    @Test
    void theNormalIntervalOnceItIsStable() {
        assertEquals(NORMAL, nextDelay(83_454, 83_454, NORMAL));
        // A daily sync adds a few dozen actors, and removals shrink it: both well under 1%.
        assertEquals(NORMAL, nextDelay(83_454, 83_500, NORMAL));
        assertEquals(NORMAL, nextDelay(83_454, 83_400, NORMAL));
        // Exactly 1% isn't "growing quickly".
        assertEquals(NORMAL, nextDelay(10_000, 10_100, NORMAL));
        assertEquals(WHILE_LOADING, nextDelay(10_000, 10_101, NORMAL));
    }

    @Test
    void aConfiguredIntervalOfAMinuteOrLessIsKept() {
        // The e2e run sets one minute already, or less.
        assertEquals(Duration.ofSeconds(30), nextDelay(0, 0, Duration.ofSeconds(30)));
        assertEquals(Duration.ofMinutes(1), nextDelay(0, 500, Duration.ofMinutes(1)));
    }
}
