package readapi.infrastructure.cassandra;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.AsyncResultSet;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;
import readapi.domain.model.Actor;
import readapi.domain.model.Article;
import readapi.domain.model.FeedItem;
import readapi.domain.model.NewsLink;
import readapi.domain.model.PageCursor;
import readapi.domain.port.ActorReadStore;

import java.time.LocalDate;
import java.time.MonthDay;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * {@link ActorReadStore} over the serving tables, on the CqlSession Spring Boot configures
 * from {@code spring.cassandra.*} (keyspace and LOCAL_ONE included). Every method is made of
 * prepared single-partition or point reads, so the API can't express a query the data model
 * doesn't support (ADR-0043). The one exception is {@link #allActors()}, the documented full
 * scan behind the in-memory search index (ADR-0050). Explicit CQL rather than Spring Data repositories keeps that
 * visible. Stored text becomes typed values here ({@link TextValues}).
 */
@Repository
@Profile("!dev")
class CassandraActorReadStore implements ActorReadStore {

    private static final DateTimeFormatter MONTH_DAY = DateTimeFormatter.ofPattern("MM-dd");

    private final CqlSession session;
    private final PreparedStatement bornOn;
    private final PreparedStatement latestNews;
    private final PreparedStatement newsBefore;
    private final PreparedStatement newsSameSecond;
    private final PreparedStatement actor;
    private final PreparedStatement article;
    private final PreparedStatement newsOn;
    private final PreparedStatement newsOnBefore;
    private final PreparedStatement newsOnSameSecond;

    CassandraActorReadStore(CqlSession session) {
        this.session = session;
        bornOn = session.prepare("SELECT idActor, name, birthDate, deathDate, sitelinks, description, image FROM actors_by_birthday WHERE monthDay = ?");
        latestNews = session.prepare("SELECT newsId, publishedAt, title, link, source, role, summary FROM news_by_actor WHERE idActor = ? LIMIT ?");
        newsBefore = session.prepare("SELECT newsId, publishedAt, title, link, source, role, summary FROM news_by_actor "
                + "WHERE idActor = ? AND publishedAt < ? LIMIT ?");
        newsSameSecond = session.prepare("SELECT newsId, publishedAt, title, link, source, role, summary FROM news_by_actor "
                + "WHERE idActor = ? AND publishedAt = ? AND newsId > ? LIMIT ?");
        actor = session.prepare("SELECT idActor, name, birthDate, deathDate, sitelinks, imdbId, tmdbId, description, image, knownFor, awards FROM actors WHERE idActor = ?");
        article = session.prepare("SELECT id, title, summary, link, source, publishedAt FROM news WHERE id = ?");
        newsOn = session.prepare("SELECT newsId, publishedAt, title, link, source, actors, summary FROM news_by_day WHERE day = ? LIMIT ?");
        newsOnBefore = session.prepare("SELECT newsId, publishedAt, title, link, source, actors, summary FROM news_by_day "
                + "WHERE day = ? AND publishedAt < ? LIMIT ?");
        newsOnSameSecond = session.prepare("SELECT newsId, publishedAt, title, link, source, actors, summary FROM news_by_day "
                + "WHERE day = ? AND publishedAt = ? AND newsId > ? LIMIT ?");
    }

    @Override
    public List<Actor> bornOn(MonthDay day) {
        List<Actor> out = new ArrayList<>();
        for (Row r : session.execute(bornOn.bind(day.format(MONTH_DAY)))) {
            out.add(new Actor(r.getString("idActor"), r.getString("name"), TextValues.date(r.getString("birthDate")),
                    TextValues.date(r.getString("deathDate")), r.isNull("sitelinks") ? null : r.getInt("sitelinks"),
                    null, null, r.getString("description"), r.getString("image")));
        }
        return out;
    }

    @Override
    public Map<String, List<NewsLink>> latestNews(List<String> actorIds, int perActor) {
        Map<String, CompletableFuture<AsyncResultSet>> pending = new LinkedHashMap<>();
        for (String id : actorIds) {
            pending.put(id, session.executeAsync(latestNews.bind(id, perActor)).toCompletableFuture());
        }
        Map<String, List<NewsLink>> out = new LinkedHashMap<>();
        // LIMIT is small, so each result fits in its first page.
        pending.forEach((id, future) -> out.put(id, links(future.join().currentPage())));
        return out;
    }

    @Override
    public Optional<Actor> findActor(String actorId) {
        Row r = session.execute(actor.bind(actorId)).one();
        return r == null ? Optional.empty() : Optional.of(new Actor(r.getString("idActor"), r.getString("name"),
                TextValues.date(r.getString("birthDate")), TextValues.date(r.getString("deathDate")),
                TextValues.integer(r.getString("sitelinks")), r.getString("imdbId"), r.getString("tmdbId"),
                r.getString("description"), r.getString("image"), TextValues.works(r.getString("knownFor")),
                TextValues.awards(r.getString("awards"))));
    }

    @Override
    public List<NewsLink> news(String actorId, int limit, PageCursor before) {
        if (before == null) return links(session.execute(latestNews.bind(actorId, limit)));
        String at = TextValues.text(before.publishedAt());
        List<NewsLink> out = new ArrayList<>();
        if (before.newsId() != null) {   // the rest of the cursor's own second (ADR-0056)
            out.addAll(links(session.execute(newsSameSecond.bind(actorId, at, before.newsId(), limit))));
        }
        if (out.size() < limit) out.addAll(links(session.execute(newsBefore.bind(actorId, at, limit - out.size()))));
        return out;
    }

    @Override
    public Optional<Article> findArticle(String id) {
        Row r = session.execute(article.bind(id)).one();
        return r == null ? Optional.empty() : Optional.of(new Article(r.getString("id"), r.getString("title"),
                r.getString("summary"), r.getString("link"), r.getString("source"),
                TextValues.instant(r.getString("publishedAt"))));
    }

    @Override
    public List<FeedItem> newsOn(LocalDate day, int limit, PageCursor before) {
        if (before == null) return feedItems(session.execute(newsOn.bind(day.toString(), limit)));
        String at = TextValues.text(before.publishedAt());
        List<FeedItem> out = new ArrayList<>();
        if (before.newsId() != null) {   // the rest of the cursor's own second (ADR-0056)
            out.addAll(feedItems(session.execute(newsOnSameSecond.bind(day.toString(), at, before.newsId(), limit))));
        }
        if (out.size() < limit) {
            out.addAll(feedItems(session.execute(newsOnBefore.bind(day.toString(), at, limit - out.size()))));
        }
        return out;
    }

    private static List<FeedItem> feedItems(Iterable<Row> rows) {
        List<FeedItem> out = new ArrayList<>();
        for (Row r : rows) {
            out.add(new FeedItem(r.getString("newsId"), TextValues.instant(r.getString("publishedAt")),
                    r.getString("title"), r.getString("link"), r.getString("source"),
                    TextValues.actorRefs(r.getString("actors")), r.getString("summary")));
        }
        return out;
    }

    /** Rows per page of the full scan, and how long one page may take (ADR-0080). */
    static final int SCAN_PAGE = 2_000;
    static final java.time.Duration SCAN_TIMEOUT = java.time.Duration.ofSeconds(10);

    @Override
    public List<Actor> allActors() {
        // A full scan, paged by the driver; actors.sitelinks is text there, typed here. It runs in
        // the background, so each page may take longer than a request: with knownFor (ADR-0080),
        // pages of 5,000 rows no longer came back within the 2 s request timeout.
        List<Actor> out = new ArrayList<>(100_000);
        for (Row r : session.execute(SimpleStatement.newInstance(
                "SELECT idActor, name, birthDate, deathDate, sitelinks, description, image, knownFor FROM actors")
                .setPageSize(SCAN_PAGE).setTimeout(SCAN_TIMEOUT))) {
            String name = r.getString("name");
            if (name == null) continue;
            out.add(new Actor(r.getString("idActor"), name, TextValues.date(r.getString("birthDate")),
                    TextValues.date(r.getString("deathDate")), TextValues.integer(r.getString("sitelinks")),
                    null, null, r.getString("description"), r.getString("image"),
                    TextValues.works(r.getString("knownFor")), null));
        }
        return out;
    }

    private static List<NewsLink> links(Iterable<Row> rows) {
        List<NewsLink> out = new ArrayList<>();
        for (Row r : rows) {
            out.add(new NewsLink(r.getString("newsId"), TextValues.instant(r.getString("publishedAt")),
                    r.getString("title"), r.getString("link"), r.getString("source"), TextValues.role(r.getString("role")),
                    r.getString("summary")));
        }
        return out;
    }
}
