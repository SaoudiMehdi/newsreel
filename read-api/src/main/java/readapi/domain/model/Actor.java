package readapi.domain.model;

import java.time.LocalDate;
import java.time.Period;

/**
 * An actor from the index. Typed: whatever the store holds as text has been parsed by the
 * infrastructure layer, and a value that didn't parse is null. Rows read from
 * {@code actors_by_birthday} don't carry {@code imdbId} or {@code tmdbId}. The id is the
 * Wikidata item id (ADR-0046).
 */
public record Actor(String id, String name, LocalDate birthDate, LocalDate deathDate, Integer sitelinks,
                    String imdbId, String tmdbId) {

    /** Age on {@code today}, or age at death for someone who has died; null without a birth date. */
    public Integer ageOn(LocalDate today) {
        if (birthDate == null) return null;
        LocalDate until = deathDate != null ? deathDate : today;
        if (until.isBefore(birthDate)) return null;
        return Period.between(birthDate, until).getYears();
    }
}
