package readapi.domain.service;

import readapi.domain.model.MostRead;
import readapi.domain.port.PageviewSource;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The actors most read about on English Wikipedia yesterday (ADR-0080). Wikimedia publishes a
 * day's figures some hours after it ends, so yesterday may not be out yet: then the day before.
 * One call for the top 1,000 articles, then about 20 to turn their titles into Wikidata ids.
 *
 * Built in the background by {@link #refresh()} (at startup, then hourly), never during a
 * request: building takes several seconds, longer than the site waits for an answer. A request
 * reads the last list, filtered then, so a removal or an actor leaving the index applies at once.
 * A failed refresh keeps the last list; before the first one, the list is empty.
 */
public class MostReadService {

    /** Articles that are never about a person. */
    private static final List<String> NOT_ARTICLES = List.of("Main_Page", "Special:", "Wikipedia:", "Portal:",
            "File:", "Help:", "Category:", "Template:", "Talk:", "User:");

    private final PageviewSource source;
    private final Clock clock;
    /** An actor in the index, and not excluded (ADR-0075, ADR-0079). */
    private final Predicate<String> listed;
    private volatile MostRead last;

    public MostReadService(PageviewSource source, Clock clock, Predicate<String> listed) {
        this.source = source;
        this.clock = clock;
        this.listed = listed;
    }

    /** Up to {@code limit} listed actors, most read first, from the last refresh. Never waits. */
    public MostRead mostRead(int limit) {
        MostRead all = last;
        if (all == null) return MostRead.none(LocalDate.now(clock).minusDays(1));
        List<MostRead.Entry> shown = all.actors().stream().filter(e -> listed.test(e.actorId())).limit(limit).toList();
        return new MostRead(all.day(), shown);
    }

    /**
     * Rebuilds the list from Wikimedia. Every article with a Wikidata item is kept, listed actors
     * or not: who is listed is decided when the list is read, and the index may not be built yet.
     * An empty answer (Wikimedia down) keeps the last list.
     *
     * @return the number of articles with a Wikidata item, 0 when the last list was kept
     */
    public int refresh() {
        LocalDate today = LocalDate.now(clock);
        LocalDate day = today.minusDays(1);
        List<PageviewSource.TopArticle> top = source.topArticles(day);
        if (top.isEmpty()) {
            day = today.minusDays(2);
            top = source.topArticles(day);
        }
        if (top.isEmpty()) return 0;
        List<PageviewSource.TopArticle> articles = top.stream()
                .filter(a -> NOT_ARTICLES.stream().noneMatch(a.title()::startsWith)).toList();
        Map<String, String> ids = source.wikidataIds(articles.stream().map(PageviewSource.TopArticle::title).toList());
        if (ids.isEmpty()) return 0;
        List<MostRead.Entry> entries = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (PageviewSource.TopArticle a : articles) {
            String id = ids.get(a.title());
            // Two articles can lead to one item (a redirect): the first, most read, counts
            if (id != null && seen.add(id)) entries.add(new MostRead.Entry(id, a.views()));
        }
        last = new MostRead(day, List.copyOf(entries));
        return entries.size();
    }
}
