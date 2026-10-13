package readapi.domain.service;

import readapi.domain.model.Actor;
import readapi.domain.model.BornToday;
import readapi.domain.model.NewsLink;
import readapi.domain.port.ActorReadStore;

import java.time.Clock;
import java.time.LocalDate;
import java.time.MonthDay;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * "Who was born on this day, and what's the news about them": the page's question
 * (ADR-0043). Plain Java, no framework: the rules are tested without Spring or Cassandra.
 */
public class BornTodayService {

    /** Most actors born on a day checked for news when only those in the news are wanted (~200 on a typical day). */
    static final int MAX_CHECKED_FOR_NEWS = 1000;
    /** Links read per shown link, so that subjects can be moved ahead of more recent mentions. */
    static final int READ_FACTOR = 4;

    private final ActorReadStore store;
    private final Clock clock;

    public BornTodayService(ActorReadStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    /** Today in UTC, as everywhere in the pipeline. */
    public LocalDate today() {
        return LocalDate.now(clock);
    }

    /**
     * @param day          the day, or null for today (UTC)
     * @param inNewsOnly   keep only actors with at least one news link
     * @param limit        most actors returned
     * @param newsPerActor most news links per actor (0 for none)
     */
    public BornToday bornOn(MonthDay day, boolean inNewsOnly, int limit, int newsPerActor) {
        LocalDate today = today();
        MonthDay wanted = day != null ? day : MonthDay.from(today);

        List<Actor> born = store.bornOn(wanted);
        List<Actor> candidates = born.subList(0, Math.min(born.size(), inNewsOnly ? MAX_CHECKED_FOR_NEWS : limit));
        int read = (inNewsOnly ? Math.max(newsPerActor, 1) : newsPerActor) * READ_FACTOR;
        Map<String, List<NewsLink>> news = read == 0 ? Map.of()
                : store.latestNews(candidates.stream().map(Actor::id).toList(), read);

        List<BornToday.Entry> entries = new ArrayList<>();
        for (Actor actor : candidates) {
            List<NewsLink> links = news.getOrDefault(actor.id(), List.of());
            if (inNewsOnly && links.isEmpty()) continue;
            if (entries.size() == limit) break;
            entries.add(new BornToday.Entry(actor, actor.ageOn(today),
                    subjectsFirst(links).stream().limit(newsPerActor).toList()));
        }
        return new BornToday(wanted, today, born.size(), entries);
    }

    /**
     * {@code days} consecutive days starting at {@code from} (or today), each with its
     * {@code perDay} most notable actors, without news: the "this week" view. One
     * single-partition read per day, all at once on virtual threads: the answer takes as
     * long as the slowest day, not the sum of them. Dates follow this year's calendar, so
     * 29 February only appears in leap years; a direct {@link #bornOn} for it always works.
     */
    public List<BornToday> days(MonthDay from, int days, int perDay) {
        LocalDate today = today();
        LocalDate start = (from != null ? from : MonthDay.from(today)).atYear(today.getYear());
        try (ExecutorService reads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<BornToday>> pending = new ArrayList<>(days);
            for (int i = 0; i < days; i++) {
                MonthDay day = MonthDay.from(start.plusDays(i));
                pending.add(reads.submit(() -> bornOn(day, false, perDay, 0)));
            }
            List<BornToday> out = new ArrayList<>(days);
            for (Future<BornToday> day : pending) out.add(result(day));
            return out;
        }
    }

    /** A read's result; its failure is rethrown as it was, so errors map as they did before. */
    private static <T> T result(Future<T> future) {
        try {
            return future.get();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException r) throw r;
            if (e.getCause() instanceof Error err) throw err;
            throw new IllegalStateException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while reading birthdays", e);
        }
    }

    /** Subjects before mentions; within each group, the given (newest-first) order is kept. */
    public static List<NewsLink> subjectsFirst(List<NewsLink> links) {
        List<NewsLink> sorted = new ArrayList<>(links);
        sorted.sort(Comparator.comparingInt(l -> l.isSubject() ? 0 : 1));
        return sorted;
    }
}
