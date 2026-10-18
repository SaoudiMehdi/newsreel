package readapi.domain.service;

import readapi.domain.model.MostRead;
import readapi.domain.port.PageviewSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * The actors most read about on English Wikipedia yesterday (ADR-0080). Wikimedia publishes a
 * day's figures some hours after it ends, so yesterday may not be out yet: then the day before.
 * One call for the top 1,000 articles, then about 20 to turn their titles into Wikidata ids;
 * cached {@link #CACHE}, and a failure keeps the last answer (or none).
 */
public class MostReadService {

    /** The figures change once a day; an hour keeps the calls to about 24 sets a day at most. */
    static final Duration CACHE = Duration.ofHours(1);
    /** Articles that are never about a person. */
    private static final List<String> NOT_ARTICLES = List.of("Main_Page", "Special:", "Wikipedia:", "Portal:",
            "File:", "Help:", "Category:", "Template:", "Talk:", "User:");

    private final PageviewSource source;
    private final Clock clock;
    /** An actor in the index, and not excluded (ADR-0075, ADR-0079). */
    private final Predicate<String> listed;
    private final SingleFlightCache<LocalDate, MostRead> cache = new SingleFlightCache<>(CACHE);

    public MostReadService(PageviewSource source, Clock clock, Predicate<String> listed) {
        this.source = source;
        this.clock = clock;
        this.listed = listed;
    }

    /** Up to {@code limit} actors, most read first. */
    public MostRead mostRead(int limit) {
        LocalDate today = LocalDate.now(clock);
        MostRead all;
        try {
            all = cache.get(today, Instant.now(clock), () -> build(today));
        } catch (RuntimeException e) {
            return MostRead.none(today.minusDays(1));
        }
        List<MostRead.Entry> shown = all.actors().stream().filter(e -> listed.test(e.actorId())).limit(limit).toList();
        return new MostRead(all.day(), shown);
    }

    private MostRead build(LocalDate today) {
        LocalDate day = today.minusDays(1);
        List<PageviewSource.TopArticle> top = source.topArticles(day);
        if (top.isEmpty()) {
            day = today.minusDays(2);
            top = source.topArticles(day);
        }
        List<PageviewSource.TopArticle> articles = top.stream()
                .filter(a -> NOT_ARTICLES.stream().noneMatch(a.title()::startsWith)).toList();
        Map<String, String> ids = source.wikidataIds(articles.stream().map(PageviewSource.TopArticle::title).toList());
        List<MostRead.Entry> actors = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (PageviewSource.TopArticle a : articles) {
            String id = ids.get(a.title());
            // Two articles can lead to one person (a redirect): the first, most read, counts
            if (id != null && listed.test(id) && seen.add(id)) actors.add(new MostRead.Entry(id, a.views()));
        }
        return new MostRead(day, actors);
    }
}
