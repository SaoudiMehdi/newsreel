package readapi.domain.service;

import readapi.domain.model.FeedItem;
import readapi.domain.model.FeedPage;
import readapi.domain.model.Role;
import readapi.domain.model.Trend;
import readapi.domain.port.ActorReadStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The latest news across all actors, and who is trending (ADR-0051). Both read
 * {@code news_by_day}, one partition per UTC day, newest first.
 */
public class NewsFeedService {

    /** Days the feed looks back to fill one page; a longer quiet spell ends the feed. */
    static final int MAX_DAYS_BACK = 31;
    /** Articles read per day for trending: far above the dozens a day the feeds give. */
    static final int TRENDING_PER_DAY = 2000;
    /** Trending changes slowly; computing it reads one partition per day, so it's cached. */
    static final Duration TRENDING_CACHE = Duration.ofMinutes(10);

    private final ActorReadStore store;
    private final Clock clock;
    private final Map<String, Cached> trendingCache = new ConcurrentHashMap<>();

    private record Cached(Instant at, List<Trend> trends) {}

    public NewsFeedService(ActorReadStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    /**
     * Up to {@code limit} articles published before {@code before} (or up to now), newest
     * first, walking back one day at a time.
     */
    public FeedPage latest(Instant before, int limit) {
        LocalDate day = (before != null ? before : Instant.now(clock)).atZone(ZoneOffset.UTC).toLocalDate();
        List<FeedItem> items = new ArrayList<>(limit);
        for (int i = 0; i < MAX_DAYS_BACK && items.size() < limit; i++, day = day.minusDays(1)) {
            items.addAll(store.newsOn(day, limit - items.size(), i == 0 ? before : null));
        }
        Instant next = items.size() == limit ? items.get(limit - 1).publishedAt() : null;
        return new FeedPage(items, next);
    }

    /**
     * The actors most in the news over the last {@code days} days (today included), by score:
     * twice the articles about them, plus those mentioning them; then by articles about them.
     */
    public List<Trend> trending(int days, int limit) {
        String key = days + "/" + limit;
        Instant now = Instant.now(clock);
        Cached cached = trendingCache.get(key);
        if (cached != null && cached.at().plus(TRENDING_CACHE).isAfter(now)) return cached.trends();

        Map<String, int[]> counts = new HashMap<>();   // actor -> {about, mentions}
        LocalDate day = now.atZone(ZoneOffset.UTC).toLocalDate();
        for (int i = 0; i < days; i++, day = day.minusDays(1)) {
            for (FeedItem item : store.newsOn(day, TRENDING_PER_DAY, null)) {
                for (FeedItem.ActorRef ref : item.actors()) {
                    counts.computeIfAbsent(ref.id(), id -> new int[2])[ref.role() == Role.SUBJECT ? 0 : 1]++;
                }
            }
        }
        List<Trend> trends = counts.entrySet().stream()
                .map(e -> new Trend(e.getKey(), e.getValue()[0], e.getValue()[1]))
                .sorted(Comparator.comparingInt(Trend::score).reversed()
                        .thenComparing(Comparator.comparingInt(Trend::about).reversed())
                        .thenComparing(Trend::actorId))
                .limit(limit)
                .toList();
        trendingCache.put(key, new Cached(now, trends));
        return trends;
    }
}
