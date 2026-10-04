package readapi.infrastructure.cassandra;

import readapi.domain.model.Role;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/**
 * Stored text to typed values (ADR-0008 keeps the columns as text; ADR-0043 types them
 * once, here, at the edge). A value that doesn't parse becomes null, never an error.
 */
final class TextValues {

    private TextValues() {}

    static LocalDate date(String iso) {
        if (iso == null || iso.length() < 10) return null;
        try {
            return LocalDate.parse(iso.substring(0, 10));
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    static Integer integer(String value) {
        if (value == null) return null;
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static Instant instant(String iso) {
        if (iso == null) return null;
        try {
            return Instant.parse(iso);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** {@code subject} / {@code mentioned}; null for rows written before roles, or anything else. */
    static Role role(String value) {
        if (value == null) return null;
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "subject" -> Role.SUBJECT;
            case "mentioned" -> Role.MENTIONED;
            default -> null;
        };
    }

    /** The stored form of a publishedAt bound, as written by NewsMatcher: ISO-8601 UTC, second precision. */
    static String text(Instant instant) {
        return instant.toString();
    }
}
