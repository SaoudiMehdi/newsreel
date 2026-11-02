package readapi.domain.service;

import org.junit.jupiter.api.Test;
import readapi.domain.model.FeedItem;
import readapi.domain.model.FeedPage;
import readapi.domain.model.PageCursor;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-0051: the feed across days, paged by publishedAt, and the trending score. */
class NewsFeedServiceTest {

    private static final Clock NOW = Clock.fixed(Instant.parse("2026-10-08T12:00:00Z"), ZoneOffset.UTC);

    private final InMemoryActorReadStore store = new InMemoryActorReadStore();
    private final NewsFeedService feed = new NewsFeedService(store, NOW);

    /** An article at {@code at}, naming actors given as "Q1:subject". */
    private void article(String at, String... refs) {
        articleWithId(at, "id-" + at, refs);
    }

    /** The same, with its own id: several articles can share a time. Each from its own publisher. */
    private void articleWithId(String at, String id, String... refs) {
        articleFrom("pub-" + id + ".com", "T " + at, at, id, refs);
    }

    /** An article from {@code source} with its headline: the guards of ADR-0090 look at both. */
    private void articleFrom(String source, String title, String at, String id, String... refs) {
        Instant t = Instant.parse(at);
        List<FeedItem.ActorRef> actors = new ArrayList<>();
        for (String r : refs) {
            String[] p = r.split(":");
            actors.add(new FeedItem.ActorRef(p[0], p[1].equals("subject") ? Role.SUBJECT : Role.MENTIONED));
        }
        store.feed.computeIfAbsent(t.atZone(ZoneOffset.UTC).toLocalDate(), d -> new ArrayList<>())
                .add(new FeedItem(id, t, title, "https://example.com/" + id, source, actors));
    }

    private static List<String> times(FeedPage page) {
        return page.items().stream().map(i -> i.publishedAt().toString()).toList();
    }

    @Test
    void newestFirstAcrossDaysAndPagedByBefore() {
        // Days are stored newest first, as Cassandra returns them.
        article("2026-10-08T10:00:00Z", "Q1:subject");
        article("2026-10-08T09:00:00Z", "Q2:subject");
        article("2026-10-06T23:00:00Z", "Q1:subject");
        article("2026-10-06T08:00:00Z", "Q3:subject");

        FeedPage first = feed.latest(null, 3);
        assertEquals(List.of("2026-10-08T10:00:00Z", "2026-10-08T09:00:00Z", "2026-10-06T23:00:00Z"), times(first));
        assertEquals(Instant.parse("2026-10-06T23:00:00Z"), first.next().publishedAt());

        FeedPage second = feed.latest(first.next(), 3);
        assertEquals(List.of("2026-10-06T08:00:00Z"), times(second));
        assertNull(second.next(), "a short page is the last one");
    }

    @Test
    void articlesSharingASecondAreNeitherSkippedNorRepeated() {
        for (int i = 1; i <= 5; i++) articleWithId("2026-10-08T09:00:00Z", "id-" + i, "Q1:subject");
        article("2026-10-07T09:00:00Z", "Q2:subject");
        List<String> seen = new ArrayList<>();
        PageCursor next = null;
        do {
            FeedPage page = feed.latest(next, 2);
            page.items().forEach(i -> seen.add(i.newsId()));
            next = page.next();
        } while (next != null);
        assertEquals(List.of("id-1", "id-2", "id-3", "id-4", "id-5", "id-2026-10-07T09:00:00Z"), seen);
    }

    @Test
    void anEmptyDayDoesNotEndTheFeedButAMonthDoes() {
        article("2026-09-20T08:00:00Z", "Q1:subject");   // 18 days back: still found
        article("2026-09-01T08:00:00Z", "Q2:subject");   // 37 days back: beyond MAX_DAYS_BACK
        assertEquals(List.of("2026-09-20T08:00:00Z"), times(feed.latest(null, 10)));
    }

    @Test
    void aPastWeekIsRankedAsItClosedWithLastWeeksRanks() {
        // Today is Thursday 8 October (week 41). Week 40: 28 September to 4 October.
        article("2026-10-04T10:00:00Z", "Q1:subject");
        article("2026-10-03T10:00:00Z", "Q2:subject");
        article("2026-10-02T10:00:00Z", "Q2:subject");
        article("2026-10-05T10:00:00Z", "Q9:subject");   // week 41: not counted
        article("2026-09-25T10:00:00Z", "Q1:subject");   // week 39
        LocalDate w40 = LocalDate.of(2026, 9, 28);

        List<Trend> week = feed.week(w40, 10);
        assertEquals(List.of("Q2", "Q1"), week.stream().map(Trend::actorId).toList());
        assertEquals(List.of(0, 0, 0, 0, 1, 1, 0), week.get(0).daily(), "Monday to Sunday");
        assertNull(week.get(0).previousRank(), "not ranked the week before");
        assertEquals(1, week.get(1).previousRank(), "first in week 39");
        assertEquals(1, feed.week(w40, 1).size());
    }

    @Test
    void onlyMondaysOfWeeksThatAreOverAndInTheArchive() {
        assertNull(feed.week(LocalDate.of(2026, 10, 5), 10), "this week is not over");
        assertNull(feed.week(LocalDate.of(2026, 9, 29), 10), "a Tuesday");
        assertNull(feed.week(LocalDate.of(2024, 9, 30), 10), "older than the archive");
        assertTrue(feed.week(LocalDate.of(2026, 9, 21), 10).isEmpty(), "a week without news");
    }

    @Test
    void trendingScoresSubjectsDoubleAndRanksThem() {
        article("2026-10-08T10:00:00Z", "Q1:subject", "Q2:mentioned");
        article("2026-10-07T10:00:00Z", "Q2:mentioned");
        article("2026-10-06T10:00:00Z", "Q2:mentioned", "Q3:subject");
        article("2026-09-20T10:00:00Z", "Q9:subject");      // outside the 7 days

        List<Trend> top = feed.trending(7, 10);

        // Q2: 3 mentions over 3 days; Q1: 1 subject today (counts 2); Q3: 1 subject 2 days ago.
        assertEquals(List.of("Q2", "Q1", "Q3"), top.stream().map(Trend::actorId).toList());
        assertEquals(0, top.get(0).about());
        assertEquals(3, top.get(0).mentions());
        // No usual news to divide by: the score is the decayed weight. 2 hours old: 2 x 0.5^(2/48).
        assertEquals(2 * Math.pow(0.5, 2 / 48.0), top.get(1).score(), 1e-9);
        assertEquals(1, feed.trending(7, 1).size());
    }

    @Test
    void recentArticlesWeighMore() {
        article("2026-10-08T10:00:00Z", "Q1:subject");   // 2 hours old
        article("2026-10-02T12:00:00Z", "Q2:subject");   // 6 days old
        List<Trend> top = feed.trending(7, 10);
        assertEquals(List.of("Q1", "Q2"), top.stream().map(Trend::actorId).toList(), "same counts, newer first");
        assertEquals(1, top.get(1).about(), "the counts are not decayed");
        assertEquals(2 * Math.pow(0.5, 3), top.get(1).score(), 1e-9, "three half-lives: 6 days");
    }

    @Test
    void anActorsUsualNewsWeighsLess() {
        // This week, all 2 hours old: a steady star (10), a newcomer (4), and the star's surge (30).
        for (int i = 0; i < 30; i++) {
            String at = "2026-10-08T10:00:00Z", id = "week-" + i;
            if (i < 10) articleWithId(at, id, "Q1:mentioned", "Q3:mentioned");
            else if (i < 14) articleWithId(at, id, "Q2:mentioned", "Q3:mentioned");
            else articleWithId(at, id, "Q3:mentioned");
        }
        // The 28 days before: Q1 and Q3 had 40 mentions each, so 10 are usual for 7 days.
        for (int i = 0; i < 40; i++) {
            article(String.format("2026-09-%02dT%02d:00:00Z", 5 + i % 25, i / 25), "Q1:mentioned", "Q3:mentioned");
        }
        // Before the baseline (and outside it): ignored.
        for (int i = 0; i < 100; i++) article(String.format("2026-08-20T%02d:%02d:00Z", i / 60, i % 60), "Q2:mentioned");

        List<Trend> top = feed.trending(7, 10);
        assertEquals(List.of("Q3", "Q2", "Q1"), top.stream().map(Trend::actorId).toList(),
                "a surge beats a newcomer, who beats a star's usual week");
        double recent = Math.pow(0.5, 2 / 48.0);
        assertEquals(10 * recent / Math.sqrt(11), top.get(2).score(), 1e-9);
        assertEquals(4 * recent, top.get(1).score(), 1e-9, "no usual news: nothing to divide by");
    }

    @Test
    void eachTrendCarriesItsArticlesPerDayOldestFirst() {
        // ADR-0063: the sparkline. 7 days back from 2026-10-08: 10-02 ... 10-08.
        articleWithId("2026-10-08T09:00:00Z", "a", "Q1:subject");
        articleWithId("2026-10-08T10:00:00Z", "b", "Q1:mentioned");
        articleWithId("2026-10-06T10:00:00Z", "c", "Q1:subject");
        Trend q1 = feed.trending(7, 10).get(0);
        assertEquals(List.of(0, 0, 0, 0, 1, 0, 2), q1.daily());
        assertEquals(7, q1.daily().size());
    }

    @Test
    void eachTrendCarriesTheNewestHeadlineAboutThem() {
        // ADR-0070: the "why trending" line.
        articleWithId("2026-10-06T10:00:00Z", "old-about", "Q1:subject");
        articleWithId("2026-10-08T09:00:00Z", "new-about", "Q1:subject", "Q2:mentioned");
        articleWithId("2026-10-08T10:00:00Z", "newest-mention", "Q1:mentioned");
        articleWithId("2026-10-07T10:00:00Z", "old-mention", "Q2:mentioned");
        articleWithId("2026-09-20T10:00:00Z", "outside", "Q2:subject");   // before the 7 days
        List<Trend> top = feed.trending(7, 10);
        assertEquals("new-about", headlineOf(top, "Q1"), "about them beats a newer mention");
        assertNull(headlineOf(top, "Q2"), "only mentioned in the period: a mention explains nothing (ADR-0079)");
    }

    @Test
    void aSensitiveStoryNeitherCountsNorIsTheReason() {
        // ADR-0081, ADR-0090: an arrest or a trial never puts a person forward, nor explains the rank
        articleWithId("2026-10-07T10:00:00Z", "premiere", "Q1:subject");
        articleFrom("variety.com", "Star arrested after crash", "2026-10-08T10:00:00Z", "arrest", "Q1:subject");
        articleFrom("bbc.co.uk", "Documentary poisoned the well against Star, court hears", "2026-10-08T11:00:00Z",
                "court", "Q2:subject");
        List<Trend> top = feed.trending(7, 10);
        assertEquals(List.of("Q1"), top.stream().map(Trend::actorId).toList(), "only sensitive news: not ranked");
        assertEquals(1, top.get(0).about(), "the arrest doesn't count");
        assertEquals("premiere", top.get(0).headline().newsId(), "the plain story explains the rank");
    }

    @Test
    void atMostTwoStoriesPerPublisherCountForOneActor() {
        // ADR-0090: one site writing lists about an actor can't carry them up on its own
        for (int h = 5; h <= 9; h++) {
            articleFrom("lists.com", "List " + h, "2026-10-08T0" + h + ":00:00Z", "l" + h, "Q1:subject");
        }
        articleFrom("a.com", "Premiere", "2026-10-07T10:00:00Z", "a", "Q2:subject");
        articleFrom("b.com", "Casting", "2026-10-07T10:00:00Z", "b", "Q2:subject");
        articleFrom("c.com", "Interview", "2026-10-07T10:00:00Z", "c", "Q2:subject");
        List<Trend> top = feed.trending(7, 10);
        Trend q1 = top.stream().filter(t -> t.actorId().equals("Q1")).findFirst().orElseThrow();
        assertEquals(2, q1.about(), "five stories from one site count as its two newest");
        assertEquals("l9", q1.headline().newsId(), "the newest counted story explains the rank");
        assertEquals("Q2", top.get(0).actorId(), "three sites beat one, a day older or not");
    }

    @Test
    void aStoryAPublisherPostedTwiceCountsOnce() {
        articleFrom("variety.com", "Star Joins New Film", "2026-10-08T10:00:00Z", "v1", "Q1:subject");
        articleFrom("variety.com", "Star  joins new film ", "2026-10-08T10:05:00Z", "v2", "Q1:subject");
        articleFrom("deadline.com", "Star Joins New Film", "2026-10-08T10:10:00Z", "d1", "Q1:subject");
        assertEquals(2, feed.trending(7, 10).get(0).about(), "the same headline from another site still counts");
    }

    @Test
    void theFeedPagesBackNinetyDaysAtMost() {
        // ADR-0080: readers page back three months; the archive stays out of reach in bulk
        article("2026-10-08T10:00:00Z", "Q1:subject");
        PageCursor tooOld = new PageCursor(Instant.parse("2026-07-01T00:00:00Z"), null);

        FeedPage page = feed.latest(tooOld, 5);

        assertEquals(List.of(), page.items());
        assertNull(page.next());
    }

    @Test
    void aStoryThatOnlyMentionsActorsIsLeftOutAndThePageFilledUp() {
        // ADR-0079: the feed shows stories about an actor; a mention stays on the actor's page
        article("2026-10-08T10:00:00Z", "Q1:subject");
        article("2026-10-08T09:30:00Z", "Q2:mentioned");
        article("2026-10-08T09:00:00Z", "Q2:mentioned", "Q3:mentioned");
        article("2026-10-08T08:00:00Z", "Q3:subject", "Q2:mentioned");
        article("2026-10-08T07:00:00Z", "Q4:subject");

        FeedPage first = feed.latest(null, 2);

        assertEquals(List.of("2026-10-08T10:00:00Z", "2026-10-08T08:00:00Z"), times(first));
        assertEquals(List.of("2026-10-08T07:00:00Z"), times(feed.latest(first.next(), 2)));
    }

    @Test
    void anActorNoLongerListedNeitherShowsAStoryNorIsNamedInIt() {
        // ADR-0079: someone who left the index (ADR-0074) keeps their stored news, unseen
        NewsFeedService listed = new NewsFeedService(store, NOW, id -> !id.equals("Q9"));
        article("2026-10-08T10:00:00Z", "Q9:subject");
        article("2026-10-08T09:00:00Z", "Q1:subject", "Q9:mentioned");

        FeedPage page = listed.latest(null, 5);

        assertEquals(List.of("2026-10-08T09:00:00Z"), times(page));
        assertEquals(List.of("Q1"), page.items().get(0).actors().stream().map(FeedItem.ActorRef::id).toList());
    }

    private static String headlineOf(List<Trend> trends, String actorId) {
        FeedItem headline = trends.stream().filter(t -> t.actorId().equals(actorId)).findFirst().orElseThrow().headline();
        return headline == null ? null : headline.newsId();
    }

    @Test
    void eachTrendKnowsItsRankADayEarlier() {
        // Yesterday's window (10-01 ... 10-07) has only Q1; today, Q2's three articles lead.
        articleWithId("2026-10-07T10:00:00Z", "q1", "Q1:subject");
        for (int i = 0; i < 3; i++) articleWithId("2026-10-08T0" + i + ":00:00Z", "q2-" + i, "Q2:subject");
        List<Trend> top = feed.trending(7, 10);
        assertEquals(List.of("Q2", "Q1"), top.stream().map(Trend::actorId).toList());
        assertNull(top.get(0).previousRank(), "new to the list");
        assertEquals(1, top.get(1).previousRank(), "first yesterday, second today");
    }

    @Test
    void relatedActorsAreTheOnesNamedInTheSameArticles() {
        articleWithId("2026-10-08T09:00:00Z", "a", "Q1:subject", "Q2:mentioned");
        articleWithId("2026-10-07T09:00:00Z", "b", "Q2:subject", "Q1:mentioned");
        articleWithId("2026-10-06T09:00:00Z", "c", "Q1:subject", "Q3:mentioned");
        articleWithId("2026-10-05T09:00:00Z", "d", "Q2:subject");
        articleWithId("2026-08-20T09:00:00Z", "old", "Q1:subject", "Q4:mentioned");   // beyond 30 days
        assertEquals(List.of(new readapi.domain.model.Related("Q2", 2), new readapi.domain.model.Related("Q3", 1)),
                feed.related("Q1", 10), "most articles together first; whatever the role");
        assertEquals(List.of(new readapi.domain.model.Related("Q2", 2)), feed.related("Q1", 1));
        assertEquals(List.of(), feed.related("Q9", 10), "an actor never named with anyone");

        int reads = store.calls.size();
        feed.related("Q2", 10);
        assertEquals(reads, store.calls.size(), "built once for every actor, then cached");
    }

    /** A store whose day reads are slow and counted, safe to call from many threads. */
    private static final class SlowStore extends InMemoryActorReadStore {
        final java.util.concurrent.atomic.AtomicInteger dayReads = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public synchronized List<FeedItem> newsOn(LocalDate day, int limit, PageCursor before) {
            dayReads.incrementAndGet();
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return super.newsOn(day, limit, before);
        }
    }

    /** Runs {@code call} from {@code n} threads at once. */
    private static void atOnce(int n, Runnable call) throws Exception {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(n);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        List<java.util.concurrent.Future<?>> done = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            done.add(pool.submit(() -> {
                go.await();
                call.run();
                return null;
            }));
        }
        go.countDown();
        for (var f : done) f.get();
        pool.shutdown();
    }

    @Test
    void concurrentRequestsBuildTrendingOnceForEveryLimit() throws Exception {
        // ADR-0067: 20 requests at once read each day once (7 + 1 + 28 days), not 20 times;
        // and another limit is cut from the same ranking, not recomputed.
        SlowStore slow = new SlowStore();
        NewsFeedService service = new NewsFeedService(slow, NOW);
        atOnce(20, () -> service.trending(7, 10));
        assertEquals(7 + 1 + NewsFeedService.BASELINE_DAYS, slow.dayReads.get());
        service.trending(7, 5);
        service.trending(7, 30);
        assertEquals(7 + 1 + NewsFeedService.BASELINE_DAYS, slow.dayReads.get(), "the limit isn't part of the key");
    }

    @Test
    void concurrentRequestsBuildRelatedActorsOnce() throws Exception {
        SlowStore slow = new SlowStore();
        NewsFeedService service = new NewsFeedService(slow, NOW);
        atOnce(20, () -> service.related("Q1", 8));
        assertEquals(NewsFeedService.RELATED_DAYS, slow.dayReads.get());
    }

    @Test
    void aShorterLimitIsTheTopOfTheSameRanking() {
        for (int i = 0; i < 5; i++) articleWithId("2026-10-08T0" + i + ":00:00Z", "x" + i, "Q" + i + ":subject");
        List<Trend> all = feed.trending(7, 30);
        assertEquals(all.subList(0, 3), feed.trending(7, 3));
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
