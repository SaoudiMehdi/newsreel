package readapi.domain.port;

import readapi.domain.model.Actor;
import readapi.domain.model.Article;
import readapi.domain.model.Exclusions;
import readapi.domain.model.FeedItem;
import readapi.domain.model.NewsLink;
import readapi.domain.model.PageCursor;

import java.time.LocalDate;
import java.time.MonthDay;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The store as the public may see it (ADR-0075), around the real one. Every service reads
 * through it, so a rule applies everywhere at once:
 * <ul>
 *   <li><b>exclusions:</b> an excluded actor is never found, listed or named in an article;
 *       an excluded article is never shown; a wrong match is unlinked; an excluded photo is
 *       dropped, so the actor shows their initials;</li>
 *   <li><b>publishers' text:</b> a summary is at most a short standfirst
 *       ({@value #MAX_SUMMARY} characters), whatever older rows hold, and none at all for the
 *       sources whose terms allow headlines and links only.</li>
 * </ul>
 * Reads stay the same partition reads; filtering only drops rows, so a page can come back a
 * little short, which every list already handles.
 */
public final class ExcludingActorReadStore implements ActorReadStore {

    /** The standfirst the lists already carry (ADR-0061); the article endpoint now matches it. */
    public static final int MAX_SUMMARY = 240;

    private final ActorReadStore store;
    private final Supplier<Exclusions> exclusions;
    private final Set<String> headlineOnlySources;

    public ExcludingActorReadStore(ActorReadStore store, Supplier<Exclusions> exclusions,
                                   Set<String> headlineOnlySources) {
        this.store = store;
        this.exclusions = exclusions;
        this.headlineOnlySources = Set.copyOf(headlineOnlySources);
    }

    @Override
    public List<Actor> bornOn(MonthDay day) {
        return actors(store.bornOn(day));
    }

    @Override
    public Map<String, List<NewsLink>> latestNews(List<String> actorIds, int perActor) {
        Exclusions x = exclusions.get();
        Map<String, List<NewsLink>> out = new LinkedHashMap<>();
        store.latestNews(actorIds, perActor).forEach((id, links) -> {
            if (!x.actors().contains(id)) out.put(id, links(id, links, x));
        });
        return out;
    }

    @Override
    public Optional<Actor> findActor(String actorId) {
        Exclusions x = exclusions.get();
        if (x.actors().contains(actorId)) return Optional.empty();
        return store.findActor(actorId).map(a -> withoutExcludedPhoto(a, x));
    }

    @Override
    public List<NewsLink> news(String actorId, int limit, PageCursor before) {
        Exclusions x = exclusions.get();
        if (x.actors().contains(actorId)) return List.of();
        return links(actorId, store.news(actorId, limit, before), x);
    }

    @Override
    public Optional<Article> findArticle(String id) {
        if (exclusions.get().articles().contains(id)) return Optional.empty();
        return store.findArticle(id).map(a ->
                new Article(a.id(), a.title(), summary(a.summary(), a.source()), a.link(), a.source(), a.publishedAt()));
    }

    @Override
    public List<FeedItem> newsOn(LocalDate day, int limit, PageCursor before) {
        Exclusions x = exclusions.get();
        return store.newsOn(day, limit, before).stream()
                .filter(item -> !x.articles().contains(item.newsId()))
                .map(item -> new FeedItem(item.newsId(), item.publishedAt(), item.title(), item.link(), item.source(),
                        item.actors().stream().filter(ref -> x.shows(item.newsId(), ref.id())).toList(),
                        summary(item.summary(), item.source())))
                // An article left with nobody to show it for is no longer about our actors
                .filter(item -> !item.actors().isEmpty())
                .toList();
    }

    @Override
    public List<Actor> allActors() {
        return actors(store.allActors());
    }

    private List<Actor> actors(List<Actor> actors) {
        Exclusions x = exclusions.get();
        return actors.stream().filter(a -> !x.actors().contains(a.id())).map(a -> withoutExcludedPhoto(a, x)).toList();
    }

    private List<NewsLink> links(String actorId, List<NewsLink> links, Exclusions x) {
        return links.stream()
                .filter(l -> x.shows(l.newsId(), actorId))
                .map(l -> new NewsLink(l.newsId(), l.publishedAt(), l.title(), l.link(), l.source(), l.role(),
                        summary(l.summary(), l.source())))
                .toList();
    }

    private static Actor withoutExcludedPhoto(Actor a, Exclusions x) {
        if (a.image() == null || !x.photos().contains(a.id())) return a;
        return new Actor(a.id(), a.name(), a.birthDate(), a.deathDate(), a.sitelinks(), a.imdbId(), a.tmdbId(),
                a.description(), null);
    }

    /** None for headline-only sources; else at most {@value #MAX_SUMMARY} characters, cut at a word. */
    String summary(String summary, String source) {
        if (summary == null || (source != null && headlineOnlySources.contains(source))) return null;
        String s = summary.strip();
        if (s.isEmpty()) return null;
        if (s.length() <= MAX_SUMMARY) return s;
        // The same cut as the pipeline's standfirst (stream-processor NewsMatcher.standfirst)
        int cut = s.lastIndexOf(' ', MAX_SUMMARY - 1);
        if (cut < MAX_SUMMARY / 2) cut = MAX_SUMMARY - 1;
        return s.substring(0, cut).stripTrailing() + "…";
    }
}
