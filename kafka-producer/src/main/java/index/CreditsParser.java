package index;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import index.ActorIndexParser.IncompleteResultException;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads a {@link WikidataCreditsQuery} answer (ADR-0080): for each actor, the
 * {@value #KEPT} best-known entries, most Wikipedia sitelinks first, as the JSON array the
 * Actor record carries. Streamed, like the actor index; the same checks reject a truncated
 * answer, so a bad response publishes nothing.
 */
public final class CreditsParser {

    /** Entries kept per actor. */
    static final int KEPT = 3;

    private static final JsonFactory JSON = new JsonFactory();
    private static final String ENTITY = "http://www.wikidata.org/entity/";

    private record Entry(String id, String text, String year, int sitelinks) {}

    private CreditsParser() {}

    /** Works: actor id → [{"id","title","year"}], year null when Wikidata has none. */
    public static Map<String, String> knownFor(InputStream body) {
        return parse(body, true);
    }

    /** Awards: actor id → [{"id","label"}]. */
    public static Map<String, String> awards(InputStream body) {
        return parse(body, false);
    }

    private static Map<String, String> parse(InputStream body, boolean works) {
        Map<String, String> byActor = new HashMap<>();
        int rows = 0;
        boolean sawBindings = false;
        Long declaredTotal = null;
        try (JsonParser p = JSON.createParser(body)) {
            if (p.nextToken() != JsonToken.START_OBJECT) throw new IncompleteResultException("Not a JSON object", null);
            while (p.nextToken() == JsonToken.FIELD_NAME) {
                String field = p.currentName();
                p.nextToken();
                if ("results".equals(field) && p.currentToken() == JsonToken.START_OBJECT) {
                    while (p.nextToken() == JsonToken.FIELD_NAME) {
                        String inner = p.currentName();
                        p.nextToken();
                        if ("bindings".equals(inner) && p.currentToken() == JsonToken.START_ARRAY) {
                            sawBindings = true;
                            while (p.nextToken() == JsonToken.START_OBJECT) {
                                rows++;
                                Map<String, String> row = ActorIndexParser.readRow(p);
                                String actor = itemId(row.get("p"));
                                String entries = row.get("entries");
                                if (actor != null && entries != null) {
                                    String best = best(entries, works);
                                    if (best != null) byActor.put(actor, best);
                                }
                            }
                        } else {
                            p.skipChildren();
                        }
                    }
                } else if ("meta".equals(field) && p.currentToken() == JsonToken.START_OBJECT) {
                    declaredTotal = ActorIndexParser.readDeclaredTotal(p);
                } else {
                    p.skipChildren();
                }
            }
            if (p.currentToken() != JsonToken.END_OBJECT || p.nextToken() != null) {
                throw new IncompleteResultException("Response is not one complete JSON result", null);
            }
        } catch (IOException e) {
            throw new IncompleteResultException("Response is not a complete SPARQL JSON result (truncated or an error page)", e);
        }
        if (!sawBindings) throw new IncompleteResultException("Response has no results.bindings", null);
        if (declaredTotal != null && declaredTotal != rows) {
            throw new IncompleteResultException("Response has " + rows + " rows but declares " + declaredTotal, null);
        }
        return byActor;
    }

    /** The {@value #KEPT} entries with the most sitelinks, ties by title, as a JSON array; null if none parse. */
    static String best(String entries, boolean works) {
        List<Entry> parsed = new ArrayList<>();
        for (String raw : entries.split("\u001F")) {
            String[] f = raw.split("\u001E", -1);
            int fields = works ? 4 : 3;
            if (f.length != fields) continue;
            String id = itemId(f[0]);
            if (id == null || f[1].isBlank()) continue;
            try {
                parsed.add(new Entry(id, f[1].strip(), works ? f[2] : null, Integer.parseInt(f[fields - 1])));
            } catch (NumberFormatException e) {
                // a malformed count: leave this entry out
            }
        }
        if (parsed.isEmpty()) return null;
        parsed.sort(Comparator.comparingInt(Entry::sitelinks).reversed().thenComparing(Entry::text));
        JSONArray out = new JSONArray();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Entry e : parsed) {
            if (!seen.add(e.id())) continue;   // the same item twice (two labels): keep the first
            JSONObject o = new JSONObject().put("id", e.id());
            if (works) {
                o.put("title", e.text());
                o.put("year", e.year() != null && e.year().matches("\\d{4}") ? Integer.valueOf(e.year()) : JSONObject.NULL);
            } else {
                o.put("label", e.text());
            }
            out.put(o);
            if (out.length() == KEPT) break;
        }
        return out.toString();
    }

    /** "http://www.wikidata.org/entity/Q123" → "Q123", or null. */
    private static String itemId(String uri) {
        if (uri == null || !uri.startsWith(ENTITY)) return null;
        String id = uri.substring(ENTITY.length());
        return id.matches("Q\\d{1,12}") ? id : null;
    }
}
