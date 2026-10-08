package readapi.domain.model;

import java.time.LocalDate;
import java.time.MonthDay;
import java.util.List;

/**
 * Actors who died on a day, most notable first: "On this day" (ADR-0052).
 *
 * @param day         the day asked for
 * @param asOf        today (UTC): the anniversaries are counted to this year's date
 * @param diedThatDay how many indexed actors died that day, before the limit
 */
public record DiedOn(MonthDay day, LocalDate asOf, int diedThatDay, List<Entry> actors) {

    /**
     * One actor, with their age at death (null without a birth date) and how many years
     * this year's date is after the death: 30 for a 30th anniversary.
     */
    public record Entry(Actor actor, Integer ageAtDeath, int yearsAgo) {}
}
