package readapi.domain.port;

import org.junit.jupiter.api.Test;
import readapi.domain.model.Actor;
import readapi.domain.model.Article;
import readapi.domain.model.Exclusions;
import readapi.domain.model.FeedItem;
import readapi.domain.model.FeedItem.ActorRef;
import readapi.domain.model.NewsLink;
import readapi.domain.model.PageCursor;
import readapi.domain.model.Role;

import java.time.Instant;
import java.time.LocalDate;
import java.time.MonthDay;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-0075: what the public may see, applied to every read. */
class ExcludingActorReadStoreTest {

    private static final String A = "a".repeat(64), B = "b".repeat(64), C = "c".repeat(64);
    private static final Instant T = Instant.parse("2026-10-14T08:00:00Z");
    private static final LocalDate DAY = LocalDate.of(2026, 10, 14);

    private final InMemoryActorReadStore inner = new InMemoryActorReadStore();
    private Exclusions exclusions = Exclusions.NONE;
    private final ExcludingActorReadStore store =
            new ExcludingActorReadStore(inner, () -> exclusions, Set.of("etonline.com"));

    private static Actor actor(String id, String image) {
        return new Actor(id, "Name " + id, LocalDate.of(1980, 10, 14), null, 10, null, null, "Actor", image);
    }

    private void exclude(String... lines) {
        exclusions = Exclusions.parse(List.of(lines));
    }

    @Test
    void parsesEachKindAndReportsMalformedLines() {
        Exclusions x = Exclusions.parse(List.of(
                "# objections", "actor Q1", "photo Q2  # their request", "article " + A,
                "link " + B + " Q3", "", "actor Bob", "link " + B, "ban Q4"));
        assertEquals(Set.of("Q1"), x.actors());
        assertEquals(Set.of("Q2"), x.photos());
        assertEquals(Set.of(A), x.articles());
        assertTrue(!x.shows(B, "Q3") && x.shows(B, "Q4") && !x.shows(A, "Q4") && !x.shows(C, "Q1"));
        assertEquals(List.of("actor Bob", "link " + B, "ban Q4"), x.malformed());
    }

    @Test
    void anExcludedActorIsNeverFoundOrListed() {
        inner.actors.put("Q1", actor("Q1", "a.jpg"));
        inner.actors.put("Q2", actor("Q2", "b.jpg"));
        inner.born.put(MonthDay.of(10, 14), List.of(actor("Q1", null), actor("Q2", null)));
        inner.news.put("Q1", List.of(new NewsLink(A, T, "t", "https://x/a", "variety.com", Role.SUBJECT)));
        exclude("actor Q1");

        assertTrue(store.findActor("Q1").isEmpty());
        assertEquals(List.of("Q2"), store.bornOn(MonthDay.of(10, 14)).stream().map(Actor::id).toList());
        assertEquals(List.of("Q2"), store.allActors().stream().map(Actor::id).toList());
        assertTrue(store.news("Q1", 10, null).isEmpty());
        assertTrue(!store.latestNews(List.of("Q1", "Q2"), 3).containsKey("Q1"));
    }

    @Test
    void anExcludedPhotoLeavesTheActorWithInitials() {
        inner.actors.put("Q2", actor("Q2", "b.jpg"));
        exclude("photo Q2");
        assertNull(store.findActor("Q2").orElseThrow().image());
        assertEquals("Name Q2", store.findActor("Q2").orElseThrow().name());
    }

    @Test
    void articlesAndWrongMatchesLeaveTheFeedAndTheActorsNews() {
        inner.feed.put(DAY, List.of(
                new FeedItem(A, T, "taken down", "https://x/a", "variety.com", List.of(new ActorRef("Q2", Role.SUBJECT))),
                new FeedItem(B, T, "wrong match", "https://x/b", "variety.com",
                        List.of(new ActorRef("Q3", Role.SUBJECT), new ActorRef("Q2", Role.MENTIONED))),
                new FeedItem(C, T, "only a wrong match", "https://x/c", "variety.com", List.of(new ActorRef("Q3", Role.SUBJECT)))));
        inner.news.put("Q3", List.of(new NewsLink(B, T, "wrong match", "https://x/b", "variety.com", Role.SUBJECT)));
        inner.articles.put(A, new Article(A, "taken down", null, "https://x/a", "variety.com", T));
        exclude("article " + A, "link " + B + " Q3", "link " + C + " Q3");

        List<FeedItem> feed = store.newsOn(DAY, 10, null);
        assertEquals(List.of(B), feed.stream().map(FeedItem::newsId).toList());
        assertEquals(List.of("Q2"), feed.get(0).actors().stream().map(ActorRef::id).toList());
        assertTrue(store.news("Q3", 10, null).isEmpty());
        assertTrue(store.findArticle(A).isEmpty());
    }

    @Test
    void aPublisherWhoOptedOutHasNothingShown() {
        // ADR-0081: "source <host>" hides every stored story of that publisher at once
        inner.feed.put(DAY, List.of(
                new FeedItem(A, T, "theirs", "https://x/a", "variety.com", List.of(new ActorRef("Q2", Role.SUBJECT))),
                new FeedItem(B, T, "another's", "https://x/b", "collider.com", List.of(new ActorRef("Q2", Role.SUBJECT)))));
        inner.news.put("Q2", List.of(new NewsLink(A, T, "theirs", "https://x/a", "variety.com", Role.SUBJECT)));
        inner.articles.put(A, new Article(A, "theirs", null, "https://x/a", "variety.com", T));
        exclude("source Variety.com", "source not-a-host");

        assertEquals(List.of(B), store.newsOn(DAY, 10, null).stream().map(FeedItem::newsId).toList());
        assertTrue(store.news("Q2", 10, null).isEmpty());
        assertTrue(store.latestNews(List.of("Q2"), 3).get("Q2").isEmpty());
        assertTrue(store.findArticle(A).isEmpty());
        assertEquals(List.of("source not-a-host"), exclusions.malformed());
    }

    @Test
    void aPageThatLosesRowsIsFilledFromWhatFollows() {
        // Four stories on one day, the newest taken down: a page of 2 must still hold 2, and the
        // next page must start after the last one shown, so nothing is skipped.
        String d = "d".repeat(64);
        inner.feed.put(DAY, List.of(
                new FeedItem(A, T.plusSeconds(30), "taken down", "https://x/a", "variety.com", List.of(new ActorRef("Q2", Role.SUBJECT))),
                new FeedItem(B, T.plusSeconds(20), "b", "https://x/b", "variety.com", List.of(new ActorRef("Q2", Role.SUBJECT))),
                new FeedItem(C, T.plusSeconds(10), "c", "https://x/c", "variety.com", List.of(new ActorRef("Q2", Role.SUBJECT))),
                new FeedItem(d, T, "d", "https://x/d", "variety.com", List.of(new ActorRef("Q2", Role.SUBJECT)))));
        exclude("article " + A);

        List<FeedItem> first = store.newsOn(DAY, 2, null);
        assertEquals(List.of(B, C), first.stream().map(FeedItem::newsId).toList());
        FeedItem last = first.get(1);
        assertEquals(List.of(d), store.newsOn(DAY, 2, PageCursor.after(last.publishedAt(), last.newsId()))
                .stream().map(FeedItem::newsId).toList());

        // An actor's news the same way: a wrong match removed doesn't end the list early
        inner.news.put("Q2", List.of(
                new NewsLink(A, T.plusSeconds(30), "a", "https://x/a", "variety.com", Role.SUBJECT),
                new NewsLink(B, T.plusSeconds(20), "b", "https://x/b", "variety.com", Role.SUBJECT),
                new NewsLink(C, T.plusSeconds(10), "c", "https://x/c", "variety.com", Role.SUBJECT)));
        exclude("link " + A + " Q2");
        assertEquals(List.of(B, C), store.news("Q2", 2, null).stream().map(NewsLink::newsId).toList());
    }

    @Test
    void aByteOrderMarkDoesNotHideTheFirstLine() {
        assertEquals(Set.of("Q1"), Exclusions.parse(List.of("﻿actor Q1")).actors());
    }

    @Test
    void summariesAreAShortStandfirstAndNoneForHeadlineOnlySources() {
        String longSummary = "word ".repeat(200).strip();
        inner.articles.put(A, new Article(A, "t", longSummary, "https://x/a", "variety.com", T));
        inner.articles.put(B, new Article(B, "t", "A short one.", "https://x/b", "etonline.com", T));

        String s = store.findArticle(A).orElseThrow().summary();
        assertTrue(s.length() <= ExcludingActorReadStore.MAX_SUMMARY + 1 && s.endsWith("…"), s);
        assertNull(store.findArticle(B).orElseThrow().summary());
        assertEquals("A short one.", store.summary("A short one.", "variety.com"));
    }
}
