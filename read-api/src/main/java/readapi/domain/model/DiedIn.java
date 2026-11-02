package readapi.domain.model;

import java.time.LocalDate;
import java.util.List;

/**
 * Actors who died in a year, most notable first: "Remembered in" (ADR-0088).
 *
 * @param year         the year asked for
 * @param asOf         today (UTC)
 * @param diedThatYear how many indexed actors died that year, before the limit
 */
public record DiedIn(int year, LocalDate asOf, int diedThatYear, List<DiedOn.Entry> actors) {}
