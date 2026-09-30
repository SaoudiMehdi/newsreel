package index;

import com.imdb.common.model.Actor;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Turns a SPARQL JSON result for {@link WikidataActorQuery} into index entries.
 *
 * A SPARQL endpoint can answer HTTP 200 with a truncated body: Wikidata's own service
 * appends a Java stack trace when a query times out mid-response. So a body that isn't
 * complete, valid JSON, or whose row count disagrees with the endpoint's declared total,
 * is rejected as a whole. Publishing a silently partial index would be worse than
 * publishing nothing.
 */
public final class ActorIndexParser {

    /** The response can't be trusted as a complete result. */
    public static final class IncompleteResultException extends RuntimeException {
        IncompleteResultException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public record Result(List<Actor> actors, int rows, int skipped) {}

    private static final Pattern IMDB_PERSON_ID = Pattern.compile("nm\\d+");

    private ActorIndexParser() {}

    public static Result parse(String body) {
        JSONArray rows;
        JSONObject root;
        try {
            root = new JSONObject(body);
            rows = root.getJSONObject("results").getJSONArray("bindings");
        } catch (JSONException e) {
            throw new IncompleteResultException("Response is not a complete SPARQL JSON result (truncated or an error page)", e);
        }
        JSONObject meta = root.optJSONObject("meta"); // QLever declares its total
        if (meta != null && meta.has("result-size-total") && meta.getLong("result-size-total") != rows.length()) {
            throw new IncompleteResultException("Response has " + rows.length() + " rows but declares "
                    + meta.getLong("result-size-total"), null);
        }

        // Two Wikidata items can carry the same IMDb id; keep the more notable one.
        Map<String, Actor> byImdbId = new LinkedHashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            Actor actor = toActor(rows.getJSONObject(i));
            if (actor != null) {
                byImdbId.merge(actor.getId(), actor, (a, b) -> a.getSitelinks() >= b.getSitelinks() ? a : b);
            }
        }
        // Skipped = invalid rows + duplicate IMDb ids.
        return new Result(new ArrayList<>(byImdbId.values()), rows.length(), rows.length() - byImdbId.size());
    }

    private static Actor toActor(JSONObject row) {
        String imdbId = value(row, "imdb");
        String name = value(row, "name");
        String birthDate = isoDate(value(row, "dob"));
        String entity = value(row, "p");
        Integer sitelinks = integer(value(row, "links"));
        if (imdbId == null || !IMDB_PERSON_ID.matcher(imdbId).matches()
                || name == null || name.isBlank() || birthDate == null || entity == null || sitelinks == null) {
            return null;
        }
        String wikidataId = entity.substring(entity.lastIndexOf('/') + 1);
        return Actor.fromIndex(imdbId, wikidataId, name, birthDate,
                isoDate(value(row, "dod")), sitelinks, value(row, "tmdb"));
    }

    private static String value(JSONObject row, String variable) {
        JSONObject binding = row.optJSONObject(variable);
        return binding == null ? null : binding.optString("value", null);
    }

    /** {@code 1968-09-28T00:00:00Z} → {@code 1968-09-28}; null for BCE, malformed or impossible dates. */
    static String isoDate(String xsdDateTime) {
        if (xsdDateTime == null || xsdDateTime.length() < 10 || xsdDateTime.startsWith("-")) return null;
        String date = xsdDateTime.substring(0, 10);
        try {
            LocalDate.parse(date);
            return date;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static Integer integer(String value) {
        if (value == null) return null;
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
