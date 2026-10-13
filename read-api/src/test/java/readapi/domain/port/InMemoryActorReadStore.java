package readapi.domain.port;

import readapi.domain.model.Actor;
import readapi.domain.model.Article;
import readapi.domain.model.FeedItem;
import readapi.domain.model.NewsLink;
import readapi.domain.model.PageCursor;

import java.time.Instant;
import java.time.LocalDate;
import java.time.MonthDay;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * An in-memory {@link ActorReadStore} for tests and the dev server. News lists are kept
 * newest first, as the table returns them. Records each call so tests can check what was read.
 */
public class InMemoryActorReadStore implements ActorReadStore {

    public final Map<MonthDay, List<Actor>> born = new HashMap<>();
    public final Map<String, List<NewsLink>> news = new HashMap<>();
    public final Map<String, Actor> actors = new HashMap<>();
    public final Map<String, Article> articles = new HashMap<>();
    /** news_by_day: each day newest first, as Cassandra returns it. */
    public final Map<LocalDate, List<FeedItem>> feed = new HashMap<>();
    /** Synchronized: some services read in parallel (BornTodayService.days). */
    public final List<String> calls = java.util.Collections.synchronizedList(new ArrayList<>());

    public void clear() {
        born.clear();
        news.clear();
        actors.clear();
        articles.clear();
        feed.clear();
        calls.clear();
    }

    @Override
    public List<Actor> bornOn(MonthDay day) {
        calls.add("bornOn " + day);
        return born.getOrDefault(day, List.of());
    }

    @Override
    public Map<String, List<NewsLink>> latestNews(List<String> actorIds, int perActor) {
        calls.add("latestNews " + actorIds.size() + " x " + perActor);
        Map<String, List<NewsLink>> out = new LinkedHashMap<>();
        for (String id : actorIds) {
            List<NewsLink> all = news.getOrDefault(id, List.of());
            out.put(id, all.subList(0, Math.min(perActor, all.size())));
        }
        return out;
    }

    @Override
    public Optional<Actor> findActor(String actorId) {
        return Optional.ofNullable(actors.get(actorId));
    }

    @Override
    public List<NewsLink> news(String actorId, int limit, PageCursor before) {
        calls.add("news " + actorId + " x " + limit);
        List<NewsLink> out = new ArrayList<>();
        List<NewsLink> rows = new ArrayList<>(news.getOrDefault(actorId, List.of()));
        rows.sort(Comparator.comparing(NewsLink::publishedAt).reversed().thenComparing(NewsLink::newsId));
        for (NewsLink l : rows) {   // clustering order: publishedAt DESC, newsId ASC
            if (before != null && !before.admits(l.publishedAt(), l.newsId())) continue;
            out.add(l);
            if (out.size() == limit) break;
        }
        return out;
    }

    @Override
    public Optional<Article> findArticle(String id) {
        return Optional.ofNullable(articles.get(id));
    }

    @Override
    public List<FeedItem> newsOn(LocalDate day, int limit, PageCursor before) {
        calls.add("newsOn " + day);
        List<FeedItem> out = new ArrayList<>();
        List<FeedItem> rows = new ArrayList<>(feed.getOrDefault(day, List.of()));
        rows.sort(Comparator.comparing(FeedItem::publishedAt).reversed().thenComparing(FeedItem::newsId));
        for (FeedItem item : rows) {   // clustering order: publishedAt DESC, newsId ASC
            if (before != null && !before.admits(item.publishedAt(), item.newsId())) continue;
            if (out.size() == limit) break;
            out.add(item);
        }
        return out;
    }

    @Override
    public List<Actor> allActors() {
        calls.add("allActors");
        // Every actor the sample data knows, from the profiles and the birthday lists, once each.
        Map<String, Actor> all = new LinkedHashMap<>(actors);
        born.values().forEach(day -> day.forEach(a -> all.putIfAbsent(a.id(), a)));
        return new ArrayList<>(all.values());
    }
}
