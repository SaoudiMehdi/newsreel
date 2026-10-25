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
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.ToIntFunction;

/**
 * Reads a {@link WikidataCreditsQuery} answer (ADR-0080): for each actor, the
 * {@value #KEPT} best-known entries, as the JSON array the
 * Actor record carries. Streamed, like the actor index; the same checks reject a truncated
 * answer, so a bad response publishes nothing.
 */
public final class CreditsParser {

    /** Entries kept per actor. */
    static final int KEPT = 3;

    private static final JsonFactory JSON = new JsonFactory();
    private static final String ENTITY = "http://www.wikidata.org/entity/";

    private record Entry(String id, String text, String year, int sitelinks, int rank) {}

    private CreditsParser() {}

    /** Works: actor id → [{"id","title","year"}], year null when Wikidata has none. */
    public static Map<String, String> knownFor(InputStream body) {
        return knownFor(body, Map.of(), Map.of());
    }

    /**
     * Works, ranked by what they say about the actor (ADR-0084): first those cited in their
     * awards and nominations ({@code cited}), then those Wikidata names as their notable works
     * ({@code notable}), then the best known. Popularity alone put a cameo in a famous film
     * ahead of the roles someone is known for.
     */
    public static Map<String, String> knownFor(InputStream body, Map<String, Set<String>> cited,
                                               Map<String, Set<String>> notable) {
        return parse(body, (actor, entries) -> {
            Set<String> c = cited.getOrDefault(actor, Set.of()), n = notable.getOrDefault(actor, Set.of());
            return best(entries, true, id -> c.contains(id) ? 2 : n.contains(id) ? 1 : 0);
        });
    }

    /** Awards: actor id → [{"id","label"}]. */
    public static Map<String, String> awards(InputStream body) {
        return awards(body, Map.of());
    }

    /**
     * Awards, those given for a work first ({@code forWork}, ADR-0084): an Oscar for a role
     * before an honour or a list such as Time 100.
     */
    public static Map<String, String> awards(InputStream body, Map<String, Set<String>> forWork) {
        return parse(body, (actor, entries) -> {
            Set<String> f = forWork.getOrDefault(actor, Set.of());
            return best(entries, false, id -> f.contains(id) ? 1 : 0);
        });
    }

    /** An answer listing items per actor ({@link WikidataCreditsQuery#items}): actor id → item ids. */
    public static Map<String, Set<String>> itemsPerActor(InputStream body) {
        Map<String, Set<String>> byActor = new HashMap<>();
        parse(body, (actor, entries) -> {
            Set<String> works = new java.util.HashSet<>();
            for (String raw : entries.split("\u001F")) {
                String id = itemId(raw.strip());
                if (id != null) works.add(id);
            }
            if (!works.isEmpty()) byActor.put(actor, Set.copyOf(works));
            return null;
        });
        return byActor;
    }

    private static Map<String, String> parse(InputStream body, BiFunction<String, String, String> perActor) {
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
                                    String best = perActor.apply(actor, entries);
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

    static String best(String entries, boolean works) {
        return best(entries, works, id -> 0);
    }

    /**
     * The {@value #KEPT} best entries as a JSON array, null if none parse: the highest
     * {@code rank} first (what Wikidata says about the actor), then the most sitelinks, ties by
     * title.
     */
    static String best(String entries, boolean works, ToIntFunction<String> rank) {
        List<Entry> parsed = new ArrayList<>();
        for (String raw : entries.split("\u001F")) {
            String[] f = raw.split("\u001E", -1);
            int fields = works ? 4 : 3;
            if (f.length != fields) continue;
            String id = itemId(f[0]);
            if (id == null || f[1].isBlank()) continue;
            try {
                parsed.add(new Entry(id, f[1].strip(), works ? f[2] : null, Integer.parseInt(f[fields - 1]),
                        rank.applyAsInt(id)));
            } catch (NumberFormatException e) {
                // a malformed count: leave this entry out
            }
        }
        if (parsed.isEmpty()) return null;
        parsed.sort(Comparator.comparingInt(Entry::rank).reversed()
                .thenComparing(Comparator.comparingInt(Entry::sitelinks).reversed())
                .thenComparing(Entry::text));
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
