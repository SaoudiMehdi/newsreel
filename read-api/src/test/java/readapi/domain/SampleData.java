package readapi.domain;

import readapi.domain.model.Actor;
import readapi.domain.model.Article;
import readapi.domain.model.FeedItem;
import readapi.domain.model.NewsLink;
import readapi.domain.model.Role;
import readapi.domain.port.InMemoryActorReadStore;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.MonthDay;
import java.time.ZoneOffset;
import java.util.List;

/**
 * The fixture shared by the domain and web tests: today is 2026-10-04 (UTC). Anne Hathaway
 * (born 11-12) has four news links, newest first, alternating mention and subject; an actor
 * born the same day has none; an actor born 10-04 has died.
 */
public final class SampleData {

    public static final Clock TODAY = Clock.fixed(Instant.parse("2026-10-04T12:00:00Z"), ZoneOffset.UTC);
    public static final String HATHAWAY = "Q36301", NOBODY = "Q100000001", OLD_STAR = "Q100000002";
    public static final MonthDay NOV_12 = MonthDay.of(11, 12), OCT_4 = MonthDay.of(10, 4);
    public static final String ARTICLE = "a".repeat(64);

    private SampleData() {}

    /** A 64-hex news id, like the real ones (SHA-256 of the link): "000…03" for "3". */
    public static String newsId(String n) {
        return String.format("%064d", Long.parseLong(n));
    }

    public static NewsLink link(String n, String at, Role role) {
        return new NewsLink(newsId(n), Instant.parse(at), "Title " + n, "https://example.com/" + n, "variety.com", role);
    }

    /** {@code l} with a summary (ADR-0061). */
    public static NewsLink withSummary(NewsLink l, String summary) {
        return new NewsLink(l.newsId(), l.publishedAt(), l.title(), l.link(), l.source(), l.role(), summary);
    }

    public static void load(InMemoryActorReadStore store) {
        store.clear();
        Actor anne = new Actor(HATHAWAY, "Anne Hathaway", LocalDate.of(1982, 11, 12), null, 120, "nm0004266", null,
                "American actress (born 1982)", "Anne Hathaway 2023.jpg",
                List.of(new readapi.domain.model.Work("Q13417189", "Interstellar", 2014),
                        new readapi.domain.model.Work("Q160071", "Brokeback Mountain", null)),
                List.of(new readapi.domain.model.Award("Q106301", "Academy Award for Best Supporting Actress")));
        store.born.put(NOV_12, List.of(anne,
                new Actor(NOBODY, "No News", LocalDate.of(1990, 11, 12), null, 10, null, null)));
        store.born.put(OCT_4, List.of(new Actor(OLD_STAR, "Old Star", LocalDate.of(1900, 10, 4),
                LocalDate.of(1950, 10, 3), 50, null, null)));
        store.news.put(HATHAWAY, List.of(
                link("4", "2026-10-04T10:00:00Z", Role.MENTIONED),
                withSummary(link("3", "2026-10-03T10:00:00Z", Role.SUBJECT), "Anne Hathaway signs on to a new film."),
                link("2", "2026-10-02T10:00:00Z", Role.MENTIONED),
                link("1", "2026-10-01T10:00:00Z", Role.SUBJECT)));
        store.actors.put(HATHAWAY, anne);
        store.actors.put("Q100000003", new Actor("Q100000003", "Bad Data", null, null, null, null, null));
        store.articles.put(ARTICLE, new Article(ARTICLE, "T", "S", "https://example.com/a", "deadline.com",
                Instant.parse("2026-10-04T10:00:00Z")));
        // news_by_day (ADR-0051): one article today, about Anne, also mentioning someone not indexed.
        store.feed.put(LocalDate.of(2026, 10, 4), List.of(new FeedItem(ARTICLE, Instant.parse("2026-10-04T10:00:00Z"),
                "Anne Hathaway joins a new film", "https://example.com/a", "deadline.com",
                List.of(new FeedItem.ActorRef(HATHAWAY, Role.SUBJECT), new FeedItem.ActorRef(NOBODY, Role.MENTIONED)),
                "The actress joins the cast of a new drama.")));
    }
}
