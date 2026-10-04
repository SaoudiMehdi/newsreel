package readapi.domain.model;

import java.time.LocalDate;
import java.time.MonthDay;
import java.util.List;

/**
 * Actors born on a day, most notable first, each with their news.
 *
 * @param day         the day asked for
 * @param asOf        the date ages are computed for (today, UTC)
 * @param bornThatDay how many indexed actors were born that day, before any filtering
 */
public record BornToday(MonthDay day, LocalDate asOf, int bornThatDay, List<Entry> actors) {

    /** One actor with their age as of {@code asOf} and their news, subjects first. */
    public record Entry(Actor actor, Integer age, List<NewsLink> news) {}
}
