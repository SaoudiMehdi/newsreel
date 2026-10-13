package index;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.newsreel.common.model.Actor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Turns a SPARQL JSON result for {@link WikidataActorQuery} into index entries.
 *
 * The result is read as a stream, one binding row at a time, so only the actors are kept in
 * memory, never the whole response or a tree of it. The full index (~80k rows) used to need
 * 512 MB parsed as one document; streamed, it fits in a fraction of that.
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

    /**
     * @param skipped   invalid rows and duplicate items
     * @param notActing people left out because their description isn't about acting (ADR-0074)
     */
    public record Result(List<Actor> actors, int rows, int skipped, int notActing) {}

    private static final Pattern WIKIDATA_ITEM_ID = Pattern.compile("Q\\d+");
    private static final Pattern IMDB_PERSON_ID = Pattern.compile("nm\\d+");
    private static final JsonFactory JSON = new JsonFactory();
    static final int MAX_DESCRIPTION = 250;
    private static final String COMMONS_FILE_PATH = "http://commons.wikimedia.org/wiki/Special:FilePath/";

    private ActorIndexParser() {}

    public static Result parse(String body) {
        return parse(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }

    /** Reads the whole stream; the caller closes it. */
    public static Result parse(InputStream body) {
        // The query returns one row per item; should an item appear twice, keep the more notable row.
        Map<String, Actor> byId = new LinkedHashMap<>();
        int notActing = 0;
        int rows = 0;
        boolean sawBindings = false;
        Long declaredTotal = null;
        try (JsonParser p = JSON.createParser(body)) {
            expect(p.nextToken(), JsonToken.START_OBJECT, "a JSON object");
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
                                Actor actor = toActor(readRow(p));
                                if (actor != null && !ActingDescription.keeps(actor.getDescription())) {
                                    notActing++;
                                } else if (actor != null) {
                                    byId.merge(actor.getId(), actor, (a, b) -> a.getSitelinks() >= b.getSitelinks() ? a : b);
                                }
                            }
                            expect(p.currentToken(), JsonToken.END_ARRAY, "the end of the bindings");
                        } else {
                            p.skipChildren();
                        }
                    }
                } else if ("meta".equals(field) && p.currentToken() == JsonToken.START_OBJECT) {
                    declaredTotal = readDeclaredTotal(p); // QLever declares its total
                } else {
                    p.skipChildren();
                }
            }
            expect(p.currentToken(), JsonToken.END_OBJECT, "the end of the result");
            if (p.nextToken() != null) {
                throw new IncompleteResultException("Response has content after the JSON result", null);
            }
        } catch (IOException e) {
            throw new IncompleteResultException("Response is not a complete SPARQL JSON result (truncated or an error page)", e);
        }
        if (!sawBindings) {
            throw new IncompleteResultException("Response has no results.bindings", null);
        }
        if (declaredTotal != null && declaredTotal != rows) {
            throw new IncompleteResultException("Response has " + rows + " rows but declares " + declaredTotal, null);
        }
        // Skipped = invalid rows + duplicate items; rows left out as not acting are counted apart.
        return new Result(new ArrayList<>(byId.values()), rows, rows - byId.size() - notActing, notActing);
    }

    /** One binding row, positioned on its START_OBJECT: variable → its "value". */
    private static Map<String, String> readRow(JsonParser p) throws IOException {
        Map<String, String> row = new HashMap<>();
        while (p.nextToken() == JsonToken.FIELD_NAME) {
            String variable = p.currentName();
            if (p.nextToken() != JsonToken.START_OBJECT) {
                p.skipChildren();
                continue;
            }
            while (p.nextToken() == JsonToken.FIELD_NAME) {
                String key = p.currentName();
                p.nextToken();
                if ("value".equals(key) && p.currentToken() == JsonToken.VALUE_STRING) {
                    row.put(variable, p.getText());
                } else {
                    p.skipChildren();
                }
            }
        }
        return row;
    }

    private static Long readDeclaredTotal(JsonParser p) throws IOException {
        Long total = null;
        while (p.nextToken() == JsonToken.FIELD_NAME) {
            String key = p.currentName();
            p.nextToken();
            if ("result-size-total".equals(key) && p.currentToken().isNumeric()) {
                total = p.getLongValue();
            } else {
                p.skipChildren();
            }
        }
        return total;
    }

    private static void expect(JsonToken actual, JsonToken expected, String what) {
        if (actual != expected) {
            throw new IncompleteResultException("Response is not a complete SPARQL JSON result: expected "
                    + what + ", found " + actual, null);
        }
    }

    private static Actor toActor(Map<String, String> row) {
        String entity = row.get("p");
        String id = entity == null ? null : entity.substring(entity.lastIndexOf('/') + 1);
        String name = row.get("name");
        String birthDate = isoDate(row.get("dob"));
        Integer sitelinks = integer(row.get("links"));
        if (id == null || !WIKIDATA_ITEM_ID.matcher(id).matches()
                || name == null || name.isBlank() || birthDate == null || sitelinks == null) {
            return null;
        }
        // Optional (ADR-0046): a malformed IMDb id is dropped, not a reason to drop the actor.
        String imdbId = row.get("imdb");
        if (imdbId != null && !IMDB_PERSON_ID.matcher(imdbId).matches()) imdbId = null;
        return Actor.fromIndex(id, imdbId, name, birthDate,
                isoDate(row.get("dod")), sitelinks, row.get("tmdb"))
                .withDetails(description(row.get("description")), commonsFile(row.get("image")));
    }

    /** Wikidata's description, trimmed and capped at {@value #MAX_DESCRIPTION} characters; null if blank. */
    static String description(String value) {
        if (value == null) return null;
        String d = value.strip();
        if (d.isEmpty()) return null;
        return d.length() <= MAX_DESCRIPTION ? d : d.substring(0, MAX_DESCRIPTION);
    }

    /**
     * {@code http://commons.wikimedia.org/wiki/Special:FilePath/Tom%20Hanks%202022.jpg} → {@code Tom Hanks 2022.jpg};
     * null for anything else. Percent-decoded only: a literal {@code +} is part of the name.
     */
    static String commonsFile(String iri) {
        if (iri == null || !iri.startsWith(COMMONS_FILE_PATH)) return null;
        String file = URLDecoder.decode(iri.substring(COMMONS_FILE_PATH.length()).replace("+", "%2B"), StandardCharsets.UTF_8);
        return file.isBlank() || file.contains("/") ? null : file;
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
