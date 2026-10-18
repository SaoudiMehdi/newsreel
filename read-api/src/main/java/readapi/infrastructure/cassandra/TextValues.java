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

    private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();

    /** The works a row's {@code knownFor} JSON lists (ADR-0080); empty when missing or unreadable. */
    static List<readapi.domain.model.Work> works(String json) {
        List<readapi.domain.model.Work> out = new ArrayList<>();
        for (tools.jackson.databind.JsonNode n : array(json)) {
            String id = n.path("id").asString(""), title = n.path("title").asString("");
            if (!ACTOR_ID.matcher(id).matches() || title.isBlank()) continue;
            Integer year = n.path("year").isInt() ? n.path("year").asInt() : null;
            out.add(new readapi.domain.model.Work(id, title, year));
        }
        return out;
    }

    /** The awards a row's {@code awards} JSON lists (ADR-0080); empty when missing or unreadable. */
    static List<readapi.domain.model.Award> awards(String json) {
        List<readapi.domain.model.Award> out = new ArrayList<>();
        for (tools.jackson.databind.JsonNode n : array(json)) {
            String id = n.path("id").asString(""), label = n.path("label").asString("");
            if (ACTOR_ID.matcher(id).matches() && !label.isBlank()) out.add(new readapi.domain.model.Award(id, label));
        }
        return out;
    }

    private static List<tools.jackson.databind.JsonNode> array(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            tools.jackson.databind.JsonNode root = JSON.readTree(json);
            List<tools.jackson.databind.JsonNode> out = new ArrayList<>();
            if (root.isArray()) root.forEach(out::add);
            return out;
        } catch (RuntimeException e) {
            return List.of();   // a bad value shows nothing rather than failing the page
        }
    }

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
