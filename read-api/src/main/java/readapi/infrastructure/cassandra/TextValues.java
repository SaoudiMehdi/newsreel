package readapi.infrastructure.cassandra;

import readapi.domain.model.FeedItem;
import readapi.domain.model.Role;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Stored text to typed values (ADR-0008 keeps the columns as text; ADR-0043 types them
 * once, here, at the edge). A value that doesn't parse becomes null, never an error.
 */
final class TextValues {

    private static final Pattern ACTOR_ID = Pattern.compile("Q\\d{1,12}");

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

    /**
     * {@code news_by_day.actors}, written by NewsMatcher as "Q36301:subject Q123:mentioned"
     * (ADR-0051). A malformed entry is skipped, never an error; order is kept (subjects first).
     */
    static List<FeedItem.ActorRef> actorRefs(String value) {
        if (value == null || value.isBlank()) return List.of();
        List<FeedItem.ActorRef> out = new ArrayList<>();
        for (String entry : value.trim().split("\\s+")) {
            int colon = entry.indexOf(':');
            if (colon < 0) continue;
            String id = entry.substring(0, colon);
            Role role = role(entry.substring(colon + 1));
            if (ACTOR_ID.matcher(id).matches() && role != null) out.add(new FeedItem.ActorRef(id, role));
        }
        return out;
    }
}
