package readapi.domain.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import readapi.domain.SampleData;
import readapi.domain.model.Activity;
import readapi.domain.model.NewsLink;
import readapi.domain.model.NewsPage;
import readapi.domain.model.PageCursor;
import readapi.domain.model.Role;
import readapi.domain.port.InMemoryActorReadStore;

import java.time.Instant;
import java.time.LocalDate;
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
        assertEquals(PageCursor.after(Instant.parse("2026-10-03T10:00:00Z"), SampleData.newsId("3")), first.next());
        NewsPage second = service.news(SampleData.HATHAWAY, null, 2, first.next());
        assertEquals(List.of("Title 2", "Title 1"), second.news().stream().map(NewsLink::title).toList());
    }

    @Test
    void articlesSharingASecondAreNeitherSkippedNorRepeated() {
        // Five undated articles from one poll share a time; pages of 2 must show all 5, once.
        List<NewsLink> same = new java.util.ArrayList<>();
        for (int i = 5; i >= 1; i--) same.add(SampleData.link(String.valueOf(i), "2026-10-04T09:00:00Z", Role.SUBJECT));
        store.news.put("Q1", same);
        List<String> seen = new java.util.ArrayList<>();
        PageCursor next = null;
        do {
            NewsPage page = service.news("Q1", null, 2, next);
            page.news().forEach(l -> seen.add(l.title()));
            next = page.next();
        } while (next != null);
        // Within a second, by news id (the table's second clustering column).
        assertEquals(List.of("Title 1", "Title 2", "Title 3", "Title 4", "Title 5"), seen);
    }

    @Test
    void aRoleFilterThatUsesItsWholeWindowStillOffersMore() {
        // 600 mentions, then one older article about them: the first window holds no subject.
        List<NewsLink> links = new java.util.ArrayList<>();
        for (int i = 0; i < 600; i++) {
            links.add(SampleData.link(String.valueOf(1000 + i), Instant.parse("2026-10-04T00:00:00Z").minusSeconds(i).toString(), Role.MENTIONED));
        }
        links.add(SampleData.link("1", "2026-09-01T00:00:00Z", Role.SUBJECT));
        store.news.put("Q1", links);
        NewsPage first = service.news("Q1", Role.SUBJECT, 20, null);
        assertTrue(first.news().isEmpty());
        assertTrue(first.next() != null, "the window was full: older subjects may exist");
        NewsPage second = service.news("Q1", Role.SUBJECT, 20, first.next());
        assertEquals(List.of("Title 1"), second.news().stream().map(NewsLink::title).toList());
        assertNull(second.next());
    }

    @Test
    void activityCountsEveryStoryPerDayAcrossPages() {
        // 1,200 stories on today's date, more than two read pages, then 3 older ones
        List<NewsLink> links = new java.util.ArrayList<>();
        for (int i = 0; i < 1200; i++) {
            links.add(SampleData.link(String.valueOf(10_000 + i),
                    Instant.parse("2026-10-04T11:00:00Z").minusSeconds(i).toString(), Role.SUBJECT));
        }
        links.add(SampleData.link("3", "2026-10-02T09:00:00Z", Role.SUBJECT));
        links.add(SampleData.link("2", "2026-09-05T09:00:00Z", Role.MENTIONED));   // the first of 30 days
        links.add(SampleData.link("1", "2026-09-04T23:59:59Z", Role.SUBJECT));     // one second too old
        store.news.put("Q1", links);

        Activity a = service.activity("Q1", 30);

        assertEquals(LocalDate.parse("2026-09-05"), a.from());
        assertEquals(LocalDate.parse("2026-10-04"), a.to());
        assertEquals(30, a.perDay().size());
        assertEquals(1200, a.perDay().get(29));
        assertEquals(1, a.perDay().get(27));
        assertEquals(1, a.perDay().get(0));
        assertEquals(1202, a.total());
    }

    @Test
    void activityOfAnActorWithoutNewsIsAllZeros() {
        Activity a = service.activity("Q1", 7);

        assertEquals(List.of(0, 0, 0, 0, 0, 0, 0), a.perDay());
    }

    @Test
    void articleIsLookedUpById() {
        assertEquals("deadline.com", service.article(SampleData.ARTICLE).orElseThrow().source());
        assertTrue(service.article("b".repeat(64)).isEmpty());
    }
}
