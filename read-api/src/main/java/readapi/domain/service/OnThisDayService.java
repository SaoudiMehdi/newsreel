package readapi.domain.service;

import readapi.domain.model.Actor;
import readapi.domain.model.DiedIn;
import readapi.domain.model.DiedOn;

import java.time.Clock;
import java.time.LocalDate;
import java.time.MonthDay;
import java.util.List;

/**
 * "On this day": the actors who died on a date, most notable first, with how long ago
 * (ADR-0052). Read from the in-memory index of {@link ActorSearchService}, which already
 * holds every death date, so it costs no Cassandra read; like search, it follows the index
 * within its refresh interval.
 */
public class OnThisDayService {

    private final ActorSearchService index;
    private final Clock clock;

    public OnThisDayService(ActorSearchService index, Clock clock) {
        this.index = index;
        this.clock = clock;
    }

    /**
     * @param day   the day, or null for today (UTC)
     * @param limit most actors returned
     */
    public DiedOn diedOn(MonthDay day, int limit) {
        LocalDate today = LocalDate.now(clock);
        MonthDay wanted = day != null ? day : MonthDay.from(today);
        List<Actor> died = index.diedOn(wanted);
        List<DiedOn.Entry> entries = died.stream().limit(limit)
                .map(a -> new DiedOn.Entry(a, a.ageOn(today), today.getYear() - a.deathDate().getYear()))
                .toList();
        return new DiedOn(wanted, today, died.size(), entries);
    }

    /**
     * The actors who died in a year, most notable first ("Remembered in", ADR-0088).
     *
     * @param year  the year, or null for this year (UTC)
     * @param limit most actors returned
     */
    public DiedIn diedIn(Integer year, int limit) {
        LocalDate today = LocalDate.now(clock);
        int wanted = year != null ? year : today.getYear();
        List<Actor> died = index.diedIn(wanted);
        List<DiedOn.Entry> entries = died.stream().limit(limit)
                .map(a -> new DiedOn.Entry(a, a.ageOn(today), today.getYear() - a.deathDate().getYear()))
                .toList();
        return new DiedIn(wanted, today, died.size(), entries);
    }
}
