package readapi.domain.service;

import org.junit.jupiter.api.Test;
import readapi.domain.model.FeedItem;
import readapi.domain.model.FeedPage;
import readapi.domain.model.Role;
import readapi.domain.model.Trend;
import readapi.domain.port.InMemoryActorReadStore;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** ADR-0051: the feed across days, paged by publishedAt, and the trending score. */
class NewsFeedServiceTest {

    private static final Clock NOW = Clock.fixed(Instant.parse("2026-10-08T12:00:00Z"), ZoneOffset.UTC);

    private final InMemoryActorReadStore store = new InMemoryActorReadStore();
    private final NewsFeedService feed = new NewsFeedService(store, NOW);

    /** An article at {@code at}, naming actors given as "Q1:subject". */
    private void article(String at, String... refs) {
        Instant t = Instant.parse(at);
        List<FeedItem.ActorRef> actors = new ArrayList<>();
        for (String r : refs) {
            String[] p = r.split(":");
            actors.add(new FeedItem.ActorRef(p[0], p[1].equals("subject") ? Role.SUBJECT : Role.MENTIONED));
        }
        store.feed.computeIfAbsent(t.atZone(ZoneOffset.UTC).toLocalDate(), d -> new ArrayList<>())
                .add(new FeedItem("id-" + at, t, "T " + at, "https://example.com/" + at, "variety.com", actors));
    }

    private static List<String> times(FeedPage page) {
        return page.items().stream().map(i -> i.publishedAt().toString()).toList();
    }

    @Test
    void newestFirstAcrossDaysAndPagedByBefore() {
        // Days are stored newest first, as Cassandra returns them.
        article("2026-10-08T10:00:00Z", "Q1:subject");
        article("2026-10-08T09:00:00Z", "Q2:subject");
        article("2026-10-06T23:00:00Z", "Q1:mentioned");
        article("2026-10-06T08:00:00Z", "Q3:subject");

        FeedPage first = feed.latest(null, 3);
        assertEquals(List.of("2026-10-08T10:00:00Z", "2026-10-08T09:00:00Z", "2026-10-06T23:00:00Z"), times(first));
        assertEquals(Instant.parse("2026-10-06T23:00:00Z"), first.next());

        FeedPage second = feed.latest(first.next(), 3);
        assertEquals(List.of("2026-10-06T08:00:00Z"), times(second));
        assertNull(second.next(), "a short page is the last one");
    }

    @Test
    void anEmptyDayDoesNotEndTheFeedButAMonthDoes() {
        article("2026-09-20T08:00:00Z", "Q1:subject");   // 18 days back: still found
        article("2026-09-01T08:00:00Z", "Q2:subject");   // 37 days back: beyond MAX_DAYS_BACK
        assertEquals(List.of("2026-09-20T08:00:00Z"), times(feed.latest(null, 10)));
    }

    @Test
    void trendingScoresSubjectsDoubleAndRanksThem() {
        article("2026-10-08T10:00:00Z", "Q1:subject", "Q2:mentioned");
        article("2026-10-07T10:00:00Z", "Q2:mentioned");
        article("2026-10-06T10:00:00Z", "Q2:mentioned", "Q3:subject");
        article("2026-09-20T10:00:00Z", "Q9:subject");      // outside the 7 days

        List<Trend> top = feed.trending(7, 10);

        // Q2: 3 mentions = 3; Q1 and Q3: 1 subject = 2 each, then by id.
        assertEquals(List.of("Q2", "Q1", "Q3"), top.stream().map(Trend::actorId).toList());
        assertEquals(new Trend("Q2", 0, 3), top.get(0));
        assertEquals(2, top.get(1).score());
        assertEquals(1, feed.trending(7, 1).size());
    }

    @Test
    void trendingIsCachedForTenMinutes() {
        article("2026-10-08T10:00:00Z", "Q1:subject");
        feed.trending(7, 10);
        int reads = store.calls.size();

        article("2026-10-08T11:00:00Z", "Q2:subject");   // new data within the cache window
        List<Trend> again = feed.trending(7, 10);

        assertEquals(reads, store.calls.size(), "the second call reads nothing");
        assertEquals(1, again.size());
    }

    @Test
    void anEmptyFeedIsEmpty() {
        FeedPage page = feed.latest(null, 20);
        assertEquals(List.of(), page.items());
        assertNull(page.next());
        assertEquals(List.of(), feed.trending(7, 10));
        assertEquals(LocalDate.of(2026, 10, 8), LocalDate.now(NOW));
    }
}
