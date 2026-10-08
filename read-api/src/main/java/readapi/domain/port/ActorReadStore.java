package readapi.domain.port;

import readapi.domain.model.Actor;
import readapi.domain.model.Article;
import readapi.domain.model.FeedItem;
import readapi.domain.model.NewsLink;
import readapi.domain.model.PageCursor;

import java.time.LocalDate;
import java.time.MonthDay;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What the domain needs to read, one partition (or point) read per method (ADR-0043).
 * Implemented by the Cassandra adapter; an in-memory fake in tests and the dev server.
 * Returns typed values: parsing the stored text is the adapter's job.
 */
public interface ActorReadStore {

    /** Actors born on {@code day}, most sitelinks first. */
    List<Actor> bornOn(MonthDay day);

    /** The latest {@code perActor} news links of each actor, newest first, read in parallel. */
    Map<String, List<NewsLink>> latestNews(List<String> actorIds, int perActor);

    Optional<Actor> findActor(String actorId);

    /** An actor's news, newest first, after the {@code before} cursor when it isn't null (ADR-0056). */
    List<NewsLink> news(String actorId, int limit, PageCursor before);

    Optional<Article> findArticle(String id);

    /**
     * The matched articles published on {@code day} (UTC), newest first, after the {@code before}
     * cursor when it isn't null: one {@code news_by_day} partition (ADR-0051, ADR-0056).
     */
    List<FeedItem> newsOn(LocalDate day, int limit, PageCursor before);

    /**
     * Every actor in the index (id, name, dates, sitelinks; no external ids): a full scan,
     * for the in-memory search index. Its only use; seconds for ~83k actors.
     */
    List<Actor> allActors();
}
