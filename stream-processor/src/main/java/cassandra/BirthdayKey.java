package cassandra;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;

/**
 * The primary key of an {@code actors_by_birthday} row: {@code ((monthDay), sitelinks, idActor)}
 * (ADR-0032). Because sitelinks and the birth date are part of the key, a change to either
 * creates a new row instead of updating the old one, so the consumer must delete the old
 * key when it differs from the new one.
 */
public record BirthdayKey(String monthDay, int sitelinks, String idActor) {

    /**
     * @return the key for an actor, or null when the actor can't be indexed by birthday
     *         (no sitelinks, e.g. an imdb8 record, or no valid full birth date)
     */
    public static BirthdayKey of(String idActor, String birthDate, Integer sitelinks) {
        if (idActor == null || birthDate == null || sitelinks == null) return null;
        try {
            LocalDate date = LocalDate.parse(birthDate);
            return new BirthdayKey(String.format("%02d-%02d", date.getMonthValue(), date.getDayOfMonth()),
                    sitelinks, idActor);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /**
     * The row to delete before writing {@code next}, or null if there is nothing stale.
     * A record that can't be indexed (next == null) never removes an existing entry: an
     * imdb8 record for the same actor must not erase the Wikidata one.
     */
    public static BirthdayKey stale(BirthdayKey previous, BirthdayKey next) {
        if (previous == null || next == null || previous.equals(next)) return null;
        return previous;
    }
}
