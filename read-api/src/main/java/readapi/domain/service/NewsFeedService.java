package readapi.domain.service;

import readapi.domain.model.FeedItem;
import readapi.domain.model.FeedPage;
import readapi.domain.model.PageCursor;
import readapi.domain.model.Related;
import readapi.domain.model.Role;
import readapi.domain.model.SensitiveTopic;
import readapi.domain.model.Trend;
import readapi.domain.port.ActorReadStore;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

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
    static final Duration TRENDING_CACHE = Duration.ofMinutes(5);
    /** How fast an article stops counting for trending: its weight halves every two days. */
    static final Duration HALF_LIFE = Duration.ofHours(48);
    /** Days before the trending window that measure an actor's usual amount of news. */
    static final int BASELINE_DAYS = 28;
    /**
     * Most stories from one publisher that count for one actor in a window (ADR-0090): a site
     * that writes many lists about one actor can't carry them up the ranking on its own.
     */
    static final int PER_PUBLISHER = 2;
    /** Days of news the related actors are counted over (ADR-0063). */
    public static final int RELATED_DAYS = 30;

    private final ActorReadStore store;
    private final Clock clock;
    private final Predicate<String> visible;
    /** Every actor ranked, per window length: a request's limit only cuts the list (ADR-0067). */
    private final SingleFlightCache<Integer, List<Trend>> trendingCache = new SingleFlightCache<>(TRENDING_CACHE);
    /** A past week's ranking hardly changes: only removals, applied when it's read. */
    static final Duration WEEK_CACHE = Duration.ofHours(6);
    /** How far back a week's ranking can be asked for: the two-year archive. */
    static final int WEEKS_BACK = 104;
    /** Every actor ranked, per past week (its Monday): The Newsreel 10's archive (ADR-0089). */
    private final SingleFlightCache<LocalDate, List<Trend>> weekCache = new SingleFlightCache<>(WEEK_CACHE);
    /** Who is named with whom, for every actor at once. */
    private final SingleFlightCache<Boolean, Map<String, Map<String, Integer>>> relatedCache =
            new SingleFlightCache<>(TRENDING_CACHE);

    /**
     * One actor's articles in a trending window: counts, decayed weight, per day, usual weight,
     * and the newest article about them.
     */
    private static final class Recent {
        int about, mentions;
        double weight, usual;
        final int[] daily;
        FeedItem newestAbout;

        void saw(FeedItem item, Role role) {
            if (role == Role.SUBJECT && isNewer(item, newestAbout) && !SensitiveTopic.in(item.title(), item.summary())) {
                newestAbout = item;
            }
        }

        /**
         * Only a story about them: one that merely mentions them would explain nothing (ADR-0079).
         * Never a sensitive one: it still counts, but isn't put forward as the reason (ADR-0081).
         */
        FeedItem headline() {
            return newestAbout;
        }

        private static boolean isNewer(FeedItem item, FeedItem than) {
            return than == null || item.publishedAt().isAfter(than.publishedAt());
        }

        Recent(int days) {
            this.daily = new int[days];
        }
    }

    /** An article counts double for the actors it's about. */
    private static int weight(Role role) {
        return role == Role.SUBJECT ? 2 : 1;
    }

    public NewsFeedService(ActorReadStore store, Clock clock) {
        this(store, clock, id -> true);
    }

    /** {@code visible}: checked on every answer, so a removal applies before the caches expire (ADR-0075). */
    public NewsFeedService(ActorReadStore store, Clock clock, Predicate<String> visible) {
        this.store = store;
        this.clock = clock;
        this.visible = visible;
    }

    /**
     * Up to {@code limit} articles after the {@code before} cursor (or from now), newest first,
     * walking back one day at a time. {@code next} is the cursor after the last one (ADR-0056).
     * The public feed pages back {@value #HISTORY_DAYS} days at most (ADR-0080): enough for
     * readers, without serving the whole two-year archive to anyone copying it in bulk.
     */
    public FeedPage latest(PageCursor before, int limit) {
        Instant oldest = Instant.now(clock).minus(Duration.ofDays(HISTORY_DAYS));
        if (before != null && !before.publishedAt().isAfter(oldest)) return new FeedPage(List.of(), null);
        LocalDate day = (before != null ? before.publishedAt() : Instant.now(clock)).atZone(ZoneOffset.UTC).toLocalDate();
        List<FeedItem> items = new ArrayList<>(limit);
        for (int i = 0; i < MAX_DAYS_BACK && items.size() < limit; i++, day = day.minusDays(1)) {
            // A day is read on from its last raw row while stories left out leave the page short
            PageCursor cursor = i == 0 ? before : null;
            for (int reads = 0; reads < MAX_READS_PER_DAY && items.size() < limit; reads++) {
                List<FeedItem> raw = store.newsOn(day, limit, cursor);
                for (FeedItem item : raw) {
                    FeedItem shown = aboutAnActor(item);
                    if (shown != null && items.size() < limit) items.add(shown);
                }
                if (raw.size() < limit) break;   // the day has no more
                FeedItem lastRaw = raw.get(raw.size() - 1);
                cursor = PageCursor.after(lastRaw.publishedAt(), lastRaw.newsId());
            }
        }
        FeedItem last = items.size() == limit ? items.get(limit - 1) : null;
        return new FeedPage(items, last == null ? null : PageCursor.after(last.publishedAt(), last.newsId()));
    }

    /** How far back the public feed pages (ADR-0080). */
    static final int HISTORY_DAYS = 90;

    /** Most reads of one day's partition to fill a page after stories are left out. */
    static final int MAX_READS_PER_DAY = 10;

    /**
     * The story as the feed shows it (ADR-0079): only the actors still listed, and only if one
     * of them is its subject. A story that merely mentions an actor stays on that actor's page.
     */
    private FeedItem aboutAnActor(FeedItem item) {
        List<FeedItem.ActorRef> refs = item.actors().stream().filter(ref -> visible.test(ref.id())).toList();
        if (refs.stream().noneMatch(ref -> ref.role() == Role.SUBJECT)) return null;
        return refs.size() == item.actors().size() ? item
                : new FeedItem(item.newsId(), item.publishedAt(), item.title(), item.link(), item.source(), refs,
                        item.summary());
    }

    /**
     * The actors trending over the last {@code days} days (today included), highest score
     * first, then most articles about them (ADR-0055). An article counts 2 for its subjects and
     * 1 for those it mentions, halved for every {@link #HALF_LIFE} of age. The sum is divided
     * by √(1 + the actor's usual weight for that many days), measured over the
     * {@link #BASELINE_DAYS} before: a newcomer with 4 articles beats a star who always has 10.
     */
    public List<Trend> trending(int days, int limit) {
        Instant now = Instant.now(clock);
        return trendingCache.get(days, now, () -> rankAll(days, now)).stream()
                .filter(t -> visible.test(t.actorId())).limit(limit).toList();
    }

    /**
     * The Newsreel 10 of a past week (ADR-0089): the 7 days from {@code monday}, scored as the
     * week closed (Sunday's last instant), each actor with their rank the week before. Null for a
     * day that isn't a Monday, a week not over yet, or one older than the archive. Recomputed
     * from {@code news_by_day}, so an actor removed since is left out of past weeks too.
     */
    public List<Trend> week(LocalDate monday, int limit) {
        LocalDate today = LocalDate.now(clock);
        if (monday.getDayOfWeek() != DayOfWeek.MONDAY || monday.plusDays(7).isAfter(today)
                || monday.isBefore(today.minusWeeks(WEEKS_BACK))) return null;
        Instant now = Instant.now(clock);
        List<Trend> shown = visibleWeek(monday, now);
        Map<String, Integer> previousRank = new HashMap<>();
        List<Trend> before = visibleWeek(monday.minusWeeks(1), now);
        for (int i = 0; i < before.size(); i++) previousRank.put(before.get(i).actorId(), i + 1);
        return shown.stream().limit(limit)
                .map(t -> new Trend(t.actorId(), t.about(), t.mentions(), t.score(), t.daily(),
                        previousRank.get(t.actorId()), t.headline()))
                .toList();
    }

    private List<Trend> visibleWeek(LocalDate monday, Instant now) {
        return weekCache.get(monday, now, () -> rankWeek(monday)).stream()
                .filter(t -> visible.test(t.actorId())).toList();
    }

    /** Every actor in the week from {@code monday}, ranked as it closed. */
    private List<Trend> rankWeek(LocalDate monday) {
        Instant closed = monday.plusDays(7).atStartOfDay(ZoneOffset.UTC).toInstant().minusMillis(1);
        List<List<FeedItem>> byDay = new ArrayList<>();
        LocalDate day = monday.plusDays(6);
        for (int i = 0; i < 7 + BASELINE_DAYS; i++, day = day.minusDays(1)) {
            byDay.add(store.newsOn(day, TRENDING_PER_DAY, null));
        }
        return ranked(score(byDay, 0, 7, closed), 7);
    }

    /** Every actor in the window, ranked, each with their rank a day earlier. */
    private List<Trend> rankAll(int days, Instant now) {
        // Every day once, newest first: today's window, the day before it (for yesterday's
        // window, ADR-0063), and the baseline behind both.
        List<List<FeedItem>> byDay = new ArrayList<>();
        LocalDate day = now.atZone(ZoneOffset.UTC).toLocalDate();
        for (int i = 0; i < days + 1 + BASELINE_DAYS; i++, day = day.minusDays(1)) {
            byDay.add(store.newsOn(day, TRENDING_PER_DAY, null));
        }
        List<Trend> today = ranked(score(byDay, 0, days, now), days);
        // The same score for the window ending a day earlier, seen from then: its ranks give
        // each actor's movement. Everyone ranked, not just the top, so a climber knows its rank.
        Map<String, Integer> previousRank = new HashMap<>();
        List<Trend> yesterday = ranked(score(byDay, 1, days, now.minus(Duration.ofDays(1))), days);
        for (int i = 0; i < yesterday.size(); i++) previousRank.put(yesterday.get(i).actorId(), i + 1);

        return today.stream()
                .map(t -> new Trend(t.actorId(), t.about(), t.mentions(), t.score(), t.daily(),
                        previousRank.get(t.actorId()), t.headline()))
                .toList();
    }

    /**
     * Scores every actor in the window of {@code days} days starting {@code offset} days back
     * in {@code byDay} (newest first), with the baseline the {@link #BASELINE_DAYS} after it,
     * and decay measured from {@code at}.
     */
    private static Map<String, Recent> score(List<List<FeedItem>> byDay, int offset, int days, Instant at) {
        // Each actor's stories per publisher first: only the heaviest PER_PUBLISHER of each count
        record Hit(FeedItem item, Role role, int day, double weight) {}
        Map<String, Map<String, List<Hit>>> hits = new HashMap<>();
        for (int i = offset; i < offset + days; i++) {
            for (FeedItem item : counted(byDay.get(i))) {
                double hours = Math.max(0, Duration.between(item.publishedAt(), at).toMinutes() / 60.0);
                double decay = Math.pow(0.5, hours / HALF_LIFE.toHours());
                for (FeedItem.ActorRef ref : item.actors()) {
                    hits.computeIfAbsent(ref.id(), id -> new HashMap<>())
                            .computeIfAbsent(String.valueOf(item.source()), s -> new ArrayList<>())
                            .add(new Hit(item, ref.role(), days - 1 - (i - offset), weight(ref.role()) * decay));
                }
            }
        }
        Map<String, Recent> recent = new HashMap<>();
        hits.forEach((id, bySource) -> {
            Recent r = new Recent(days);
            for (List<Hit> fromOne : bySource.values()) {
                fromOne.stream().sorted(Comparator.comparingDouble(Hit::weight).reversed()).limit(PER_PUBLISHER)
                        .forEach(h -> {
                            if (h.role() == Role.SUBJECT) r.about++; else r.mentions++;
                            r.weight += h.weight();
                            r.daily[h.day()]++;   // oldest first
                            r.saw(h.item(), h.role());
                        });
            }
            recent.put(id, r);
        });
        Map<String, Double> usual = new HashMap<>();   // only for the actors in the window
        for (int i = offset + days; i < offset + days + BASELINE_DAYS && !recent.isEmpty(); i++) {
            for (FeedItem item : counted(byDay.get(i))) {
                for (FeedItem.ActorRef ref : item.actors()) {
                    if (recent.containsKey(ref.id())) usual.merge(ref.id(), (double) weight(ref.role()), Double::sum);
                }
            }
        }
        recent.forEach((id, r) -> r.usual = usual.getOrDefault(id, 0.0));
        return recent;
    }

    /**
     * The stories of a day that count towards a rank (ADR-0090): none on a sensitive topic, which
     * must never be what puts a person forward (ADR-0081), and a story a publisher posted twice
     * (the same headline that day) once.
     */
    private static List<FeedItem> counted(List<FeedItem> day) {
        Set<String> seen = new HashSet<>();
        return day.stream()
                .filter(item -> !SensitiveTopic.in(item.title(), item.summary()))
                .filter(item -> seen.add(item.source() + "\n"
                        + String.valueOf(item.title()).strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT)))
                .toList();
    }

    /** Scores into trends, highest first, then most articles about them, then by id. */
    private static List<Trend> ranked(Map<String, Recent> recent, int days) {
        return recent.entrySet().stream()
                .map(e -> {
                    Recent r = e.getValue();
                    double expected = r.usual * days / BASELINE_DAYS;
                    return new Trend(e.getKey(), r.about, r.mentions, r.weight / Math.sqrt(1 + expected),
                            java.util.Arrays.stream(r.daily).boxed().toList(), null, r.headline());
                })
                .sorted(Comparator.comparingDouble(Trend::score).reversed()
                        .thenComparing(Comparator.comparingInt(Trend::about).reversed())
                        .thenComparing(Trend::actorId))
                .toList();
    }

    /**
     * The actors most often named in the same articles as {@code actorId} over the last
     * {@link #RELATED_DAYS} days, most articles together first, then by id (ADR-0063). Built
     * for every actor at once from {@code news_by_day}, and cached like trending.
     */
    public List<Related> related(String actorId, int limit) {
        Instant now = Instant.now(clock);
        if (!visible.test(actorId)) return List.of();
        return relatedCache.get(true, now, () -> countTogether(now)).getOrDefault(actorId, Map.of()).entrySet().stream()
                .filter(e -> visible.test(e.getKey()))
                .map(e -> new Related(e.getKey(), e.getValue()))
                .sorted(Comparator.comparingInt(Related::together).reversed().thenComparing(Related::actorId))
                .limit(limit)
                .toList();
    }

    /** For each actor, how many articles over {@link #RELATED_DAYS} name each other actor with them. */
    private Map<String, Map<String, Integer>> countTogether(Instant now) {
        Map<String, Map<String, Integer>> together = new HashMap<>();
        LocalDate day = now.atZone(ZoneOffset.UTC).toLocalDate();
        for (int i = 0; i < RELATED_DAYS; i++, day = day.minusDays(1)) {
            for (FeedItem item : store.newsOn(day, TRENDING_PER_DAY, null)) {
                List<String> ids = item.actors().stream().map(FeedItem.ActorRef::id).distinct().toList();
                for (String a : ids) {
                    for (String b : ids) {
                        if (!a.equals(b)) together.computeIfAbsent(a, k -> new HashMap<>()).merge(b, 1, Integer::sum);
                    }
                }
            }
        }
        return together;
    }
}
