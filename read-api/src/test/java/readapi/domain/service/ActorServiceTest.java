package readapi.domain.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import readapi.domain.SampleData;
import readapi.domain.model.NewsLink;
import readapi.domain.model.NewsPage;
import readapi.domain.model.Role;
import readapi.domain.port.InMemoryActorReadStore;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One actor, their news pages and articles, in plain Java. */
class ActorServiceTest {

    private final InMemoryActorReadStore store = new InMemoryActorReadStore();
    private final ActorService service = new ActorService(store, SampleData.TODAY);

    @BeforeEach
    void data() {
        SampleData.load(store);
    }

    @Test
    void profileCarriesTheAgeAsOfToday() {
        assertEquals(43, service.profile(SampleData.HATHAWAY).orElseThrow().age());
        assertTrue(service.profile("Q999999999").isEmpty());
        assertNull(service.profile("Q100000003").orElseThrow().age());
    }

    @Test
    void roleFilterReadsAWindowAndKeepsOnlyThatRole() {
        NewsPage subjects = service.news(SampleData.HATHAWAY, Role.SUBJECT, 20, null);
        assertEquals(List.of("Title 3", "Title 1"), subjects.news().stream().map(NewsLink::title).toList());
        assertNull(subjects.next(), "fewer than the limit: last page");
        assertTrue(store.calls.contains("news " + SampleData.HATHAWAY + " x " + ActorService.ROLE_FILTER_WINDOW));
    }

    @Test
    void pagesFollowEachOtherWithoutGapsOrRepeats() {
        NewsPage first = service.news(SampleData.HATHAWAY, null, 2, null);
        assertEquals(Instant.parse("2026-10-03T10:00:00Z"), first.next());
        NewsPage second = service.news(SampleData.HATHAWAY, null, 2, first.next());
        assertEquals(List.of("Title 2", "Title 1"), second.news().stream().map(NewsLink::title).toList());
    }

    @Test
    void articleIsLookedUpById() {
        assertEquals("deadline.com", service.article(SampleData.ARTICLE).orElseThrow().source());
        assertTrue(service.article("b".repeat(64)).isEmpty());
    }
}
