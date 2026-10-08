package readapi.domain.service;

import readapi.domain.model.FeedItem;
import readapi.domain.model.FeedPage;
import readapi.domain.model.PageCursor;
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
    /** How fast an article stops counting for trending: its weight halves every two days. */
    static final Duration HALF_LIFE = Duration.ofHours(48);
    /** Days before the trending window that measure an actor's usual amount of news. */
    static final int BASELINE_DAYS = 28;

    private final ActorReadStore store;
    private final Clock clock;
    private final Map<String, Cached> trendingCache = new ConcurrentHashMap<>();

    private record Cached(Instant at, List<Trend> trends) {}

    /** One actor's articles in the trending window, and their decayed weight. */
    private static final class Recent {
        int about, mentions;
        double weight;
    }

    /** An article counts double for the actors it's about. */
    private static int weight(Role role) {
        return role == Role.SUBJECT ? 2 : 1;
    }

    public NewsFeedService(ActorReadStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    /**
     * Up to {@code limit} articles after the {@code before} cursor (or from now), newest first,
     * walking back one day at a time. {@code next} is the cursor after the last one (ADR-0056).
     */
    public FeedPage latest(PageCursor before, int limit) {
        LocalDate day = (before != null ? before.publishedAt() : Instant.now(clock)).atZone(ZoneOffset.UTC).toLocalDate();
        List<FeedItem> items = new ArrayList<>(limit);
        for (int i = 0; i < MAX_DAYS_BACK && items.size() < limit; i++, day = day.minusDays(1)) {
            items.addAll(store.newsOn(day, limit - items.size(), i == 0 ? before : null));
        }
        FeedItem last = items.size() == limit ? items.get(limit - 1) : null;
        return new FeedPage(items, last == null ? null : PageCursor.after(last.publishedAt(), last.newsId()));
    }

    /**
     * The actors trending over the last {@code days} days (today included), highest score
     * first, then most articles about them (ADR-0055). An article counts 2 for its subjects and
     * 1 for those it mentions, halved for every {@link #HALF_LIFE} of age. The sum is divided
     * by √(1 + the actor's usual weight for that many days), measured over the
     * {@link #BASELINE_DAYS} before: a newcomer with 4 articles beats a star who always has 10.
     */
    public List<Trend> trending(int days, int limit) {
        String key = days + "/" + limit;
        Instant now = Instant.now(clock);
        Cached cached = trendingCache.get(key);
        if (cached != null && cached.at().plus(TRENDING_CACHE).isAfter(now)) return cached.trends();

        Map<String, Recent> recent = new HashMap<>();
        LocalDate day = now.atZone(ZoneOffset.UTC).toLocalDate();
        for (int i = 0; i < days; i++, day = day.minusDays(1)) {
            for (FeedItem item : store.newsOn(day, TRENDING_PER_DAY, null)) {
                double hours = Math.max(0, Duration.between(item.publishedAt(), now).toMinutes() / 60.0);
                double decay = Math.pow(0.5, hours / HALF_LIFE.toHours());
                for (FeedItem.ActorRef ref : item.actors()) {
                    Recent r = recent.computeIfAbsent(ref.id(), id -> new Recent());
                    if (ref.role() == Role.SUBJECT) r.about++; else r.mentions++;
                    r.weight += weight(ref.role()) * decay;
                }
            }
        }
        Map<String, Double> usual = new HashMap<>();   // only for the actors in the window
        for (int i = 0; i < BASELINE_DAYS && !recent.isEmpty(); i++, day = day.minusDays(1)) {
            for (FeedItem item : store.newsOn(day, TRENDING_PER_DAY, null)) {
                for (FeedItem.ActorRef ref : item.actors()) {
                    if (recent.containsKey(ref.id())) usual.merge(ref.id(), (double) weight(ref.role()), Double::sum);
                }
            }
        }
        List<Trend> trends = recent.entrySet().stream()
                .map(e -> {
                    double expected = usual.getOrDefault(e.getKey(), 0.0) * days / BASELINE_DAYS;
                    Recent r = e.getValue();
                    return new Trend(e.getKey(), r.about, r.mentions, r.weight / Math.sqrt(1 + expected));
                })
                .sorted(Comparator.comparingDouble(Trend::score).reversed()
                        .thenComparing(Comparator.comparingInt(Trend::about).reversed())
                        .thenComparing(Trend::actorId))
                .limit(limit)
                .toList();
        trendingCache.put(key, new Cached(now, trends));
        return trends;
    }
}
