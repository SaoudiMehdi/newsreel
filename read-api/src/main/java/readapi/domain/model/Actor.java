package readapi.domain.model;

import java.time.LocalDate;
import java.time.Period;

/**
 * An actor from the index. Typed: whatever the store holds as text has been parsed by the
 * infrastructure layer, and a value that didn't parse is null. Rows read from
 * {@code actors_by_birthday} don't carry {@code imdbId} or {@code tmdbId}. The id is the
 * Wikidata item id (ADR-0046). {@code description} is Wikidata's English one ("American actress
 * (born 1982)") and {@code image} a Wikimedia Commons file name; either can be null.
 * {@code knownFor} and {@code awards} come from Wikidata (ADR-0080): at most three each, best known
 * first; empty when there are none or the row predates them.
 */
public record Actor(String id, String name, LocalDate birthDate, LocalDate deathDate, Integer sitelinks,
                    String imdbId, String tmdbId, String description, String image, java.util.List<Work> knownFor,
                    java.util.List<Award> awards) {

    public Actor {
        knownFor = knownFor == null ? java.util.List.of() : java.util.List.copyOf(knownFor);
        awards = awards == null ? java.util.List.of() : java.util.List.copyOf(awards);
    }

    /** Without works or awards. */
    public Actor(String id, String name, LocalDate birthDate, LocalDate deathDate, Integer sitelinks,
                 String imdbId, String tmdbId, String description, String image) {
        this(id, name, birthDate, deathDate, sitelinks, imdbId, tmdbId, description, image, null, null);
    }

    /** Without description or image, e.g. a row that predates them. */
    public Actor(String id, String name, LocalDate birthDate, LocalDate deathDate, Integer sitelinks,
                 String imdbId, String tmdbId) {
        this(id, name, birthDate, deathDate, sitelinks, imdbId, tmdbId, null, null);
    }

    /** Age on {@code today}, or age at death for someone who has died; null without a birth date. */
    public Integer ageOn(LocalDate today) {
        if (birthDate == null) return null;
        LocalDate until = deathDate != null ? deathDate : today;
        if (until.isBefore(birthDate)) return null;
        return Period.between(birthDate, until).getYears();
    }
}
