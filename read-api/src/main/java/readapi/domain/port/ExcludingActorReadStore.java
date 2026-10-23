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
import java.util.ArrayList;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The store as the public may see it (ADR-0075), around the real one. Every service reads
 * through it, so a rule applies everywhere at once:
 * <ul>
 *   <li><b>exclusions:</b> an excluded actor is never found, listed or named in an article;
 *       an excluded article is never shown; a wrong match is unlinked; an excluded photo is
 *       dropped, so the actor shows their initials; a publisher who opted out has nothing
 *       shown (ADR-0081);</li>
 *   <li><b>publishers' text:</b> a summary is at most a short standfirst
 *       ({@value #MAX_SUMMARY} characters), whatever older rows hold, and none at all for the
 *       sources whose terms allow headlines and links only.</li>
 * </ul>
 * Reads stay the same partition reads. A page that loses rows to the rules is filled up by
 * reading on from where it stopped, so a removal never ends a page, a day or an actor's news
 * early ({@link #filled}).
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
        return filled(limit, before, (n, cursor) -> store.news(actorId, n, cursor),
                l -> x.shows(l.newsId(), actorId) && !x.hidesSource(l.source()) ? shown(l) : null,
                l -> l.publishedAt() == null ? null : PageCursor.after(l.publishedAt(), l.newsId()));
    }

    @Override
    public Optional<Article> findArticle(String id) {
        Exclusions x = exclusions.get();
        if (x.articles().contains(id)) return Optional.empty();
        return store.findArticle(id).filter(a -> !x.hidesSource(a.source())).map(a ->
                new Article(a.id(), a.title(), summary(a.summary(), a.source()), a.link(), a.source(), a.publishedAt()));
    }

    @Override
    public List<FeedItem> newsOn(LocalDate day, int limit, PageCursor before) {
        Exclusions x = exclusions.get();
        return filled(limit, before, (n, cursor) -> store.newsOn(day, n, cursor), item -> {
            if (x.articles().contains(item.newsId()) || x.hidesSource(item.source())) return null;
            List<FeedItem.ActorRef> refs = item.actors().stream().filter(ref -> x.shows(item.newsId(), ref.id())).toList();
            // An article left with nobody to show it for is no longer about our actors
            if (refs.isEmpty()) return null;
            return new FeedItem(item.newsId(), item.publishedAt(), item.title(), item.link(), item.source(), refs,
                    summary(item.summary(), item.source()));
        }, item -> PageCursor.after(item.publishedAt(), item.newsId()));
    }

    /** Most extra reads to fill one page: a page with many removals in a row comes back short instead. */
    static final int MAX_READS = 5;

    /**
     * A page of rows that survive the rules, read again after the last raw row while removed rows
     * leave it short: otherwise a removal would end the page early, and the services, which take
     * a short page as the end of a day or of an actor's news, would skip what follows.
     *
     * @param keep the row as shown, or null to drop it
     * @param next the cursor after a raw row, or null when it can't be paged past
     */
    private static <T> List<T> filled(int limit, PageCursor before, BiFunction<Integer, PageCursor, List<T>> read,
                                      Function<T, T> keep, Function<T, PageCursor> next) {
        List<T> out = new ArrayList<>();
        PageCursor cursor = before;
        for (int reads = 0; reads < MAX_READS && out.size() < limit; reads++) {
            List<T> raw = read.apply(limit, cursor);
            for (T row : raw) {
                T shown = keep.apply(row);
                if (shown != null && out.size() < limit) out.add(shown);
            }
            if (raw.size() < limit) break;   // the source has no more
            cursor = next.apply(raw.get(raw.size() - 1));
            if (cursor == null) break;
        }
        return out;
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
        return links.stream().filter(l -> x.shows(l.newsId(), actorId) && !x.hidesSource(l.source()))
                .map(this::shown).toList();
    }

    private NewsLink shown(NewsLink l) {
        return new NewsLink(l.newsId(), l.publishedAt(), l.title(), l.link(), l.source(), l.role(),
                summary(l.summary(), l.source()));
    }

    private static Actor withoutExcludedPhoto(Actor a, Exclusions x) {
        if (a.image() == null || !x.photos().contains(a.id())) return a;
        return new Actor(a.id(), a.name(), a.birthDate(), a.deathDate(), a.sitelinks(), a.imdbId(), a.tmdbId(),
                a.description(), null, a.knownFor(), a.awards());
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
