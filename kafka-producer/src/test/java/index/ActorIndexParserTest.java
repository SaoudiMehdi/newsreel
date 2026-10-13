package index;

import com.newsreel.common.model.Actor;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ActorIndexParserTest {

    /** One binding row in QLever's shape (as returned by the live endpoint). */
    private static String row(String qid, String imdb, String name, String dob, String dod, String tmdb, String links) {
        StringBuilder b = new StringBuilder("{");
        b.append("\"p\":{\"type\":\"uri\",\"value\":\"http://www.wikidata.org/entity/").append(qid).append("\"}");
        if (imdb != null) b.append(",\"imdb\":{\"type\":\"literal\",\"value\":\"").append(imdb).append("\"}");
        if (name != null) b.append(",\"name\":{\"type\":\"literal\",\"value\":\"").append(name).append("\",\"xml:lang\":\"en\"}");
        if (dob != null) b.append(",\"dob\":{\"datatype\":\"http://www.w3.org/2001/XMLSchema#dateTime\",\"type\":\"literal\",\"value\":\"").append(dob).append("\"}");
        if (dod != null) b.append(",\"dod\":{\"datatype\":\"http://www.w3.org/2001/XMLSchema#dateTime\",\"type\":\"literal\",\"value\":\"").append(dod).append("\"}");
        if (tmdb != null) b.append(",\"tmdb\":{\"type\":\"literal\",\"value\":\"").append(tmdb).append("\"}");
        if (links != null) b.append(",\"links\":{\"type\":\"literal\",\"value\":\"").append(links).append("\"}");
        return b.append("}").toString();
    }

    private static String result(Integer declaredTotal, String... rows) {
        String meta = declaredTotal == null ? "" : ",\"meta\":{\"query-time-ms\":3331,\"result-size-total\":" + declaredTotal + "}";
        return "{\"head\":{\"vars\":[\"p\",\"imdb\",\"name\",\"dob\",\"dod\",\"tmdb\",\"links\"]},"
                + "\"results\":{\"bindings\":[" + String.join(",", rows) + "]}" + meta + "}";
    }

    @Test
    public void parsesACompleteRow() {
        ActorIndexParser.Result r = ActorIndexParser.parse(result(1,
                row("Q132616", "nm0915208", "Naomi Watts", "1968-09-28T00:00:00Z", null, "3489", "97")));

        assertEquals(1, r.actors().size());
        Actor a = r.actors().get(0);
        assertEquals("Q132616", a.getId());
        assertEquals("nm0915208", a.getImdbId());
        assertEquals("Naomi Watts", a.getName());
        assertEquals("1968-09-28", a.getBirthDate());
        assertNull(a.getDeathDate());
        assertEquals("3489", a.getTmdbId());
        assertEquals(Integer.valueOf(97), a.getSitelinks());
        assertEquals(0, r.skipped());
    }

    /** {@code row} with Wikidata's description and a P18 image, as QLever returns them. */
    private static String withDetails(String row, String description, String imageIri) {
        return row.substring(0, row.length() - 1)
                + ",\"description\":{\"type\":\"literal\",\"value\":\"" + description + "\",\"xml:lang\":\"en\"}"
                + ",\"image\":{\"type\":\"uri\",\"value\":\"" + imageIri + "\"}}";
    }

    @Test
    public void keepsTheDescriptionAndTheCommonsFileName() {
        Actor a = ActorIndexParser.parse(result(1, withDetails(
                row("Q2263", "nm0000158", "Tom Hanks", "1956-07-09T00:00:00Z", null, "31", "135"),
                "American actor and film producer (born 1956)",
                "http://commons.wikimedia.org/wiki/Special:FilePath/Tom%20Hanks%20at%20the%20Elvis%20Premiere%202022.jpg")))
                .actors().get(0);
        assertEquals("American actor and film producer (born 1956)", a.getDescription());
        assertEquals("Tom Hanks at the Elvis Premiere 2022.jpg", a.getImage());
        assertNull("both are optional", ActorIndexParser.parse(result(1,
                row("Q1", "nm1", "No details", "1990-01-02T00:00:00Z", null, null, "5"))).actors().get(0).getImage());
    }

    @Test
    public void commonsFileNamesArePercentDecodedOnly() {
        String base = "http://commons.wikimedia.org/wiki/Special:FilePath/";
        assertEquals("Anne Hathaway \"Prada\" (cropped).jpg",
                ActorIndexParser.commonsFile(base + "Anne%20Hathaway%20%22Prada%22%20%28cropped%29.jpg"));
        assertEquals("a literal + stays", "A+B.jpg", ActorIndexParser.commonsFile(base + "A+B.jpg"));
        assertEquals("Zoë.jpg", ActorIndexParser.commonsFile(base + "Zo%C3%AB.jpg"));
        assertNull("not a Commons file", ActorIndexParser.commonsFile("http://example.com/x.jpg"));
        assertNull("no path tricks", ActorIndexParser.commonsFile(base + "a%2Fb.jpg"));
        assertNull(ActorIndexParser.commonsFile(base));
        assertNull(ActorIndexParser.commonsFile(null));
    }

    @Test
    public void descriptionsAreTrimmedAndCapped() {
        assertEquals("American actress (born 1982)", ActorIndexParser.description("  American actress (born 1982) "));
        assertNull(ActorIndexParser.description("   "));
        assertEquals(ActorIndexParser.MAX_DESCRIPTION, ActorIndexParser.description("x".repeat(400)).length());
    }

    @Test
    public void peopleKnownForSomethingElseAreLeftOutAndCounted() {
        // ADR-0074: an actor occupation alone isn't enough; the description must be about acting.
        String img = "http://commons.wikimedia.org/wiki/Special:FilePath/x.jpg";
        ActorIndexParser.Result r = ActorIndexParser.parse(result(3,
                withDetails(row("Q2263", null, "Tom Hanks", "1956-07-09T00:00:00Z", null, null, "135"),
                        "American actor and film producer (born 1956)", img),
                withDetails(row("Q692", null, "William Shakespeare", "1564-04-23T00:00:00Z", null, null, "336"),
                        "English playwright and poet (1564–1616)", img),
                row("Q1", null, "No Description", "1980-01-01T00:00:00Z", null, null, "5")));

        assertEquals(List.of("Q2263", "Q1"), r.actors().stream().map(Actor::getId).toList());
        assertEquals(1, r.notActing());
        assertEquals(0, r.skipped());
    }

    @Test
    public void keepsDeathDateAndAcceptsMissingTmdbId() {
        Actor a = ActorIndexParser.parse(result(null,
                row("Q100028", "nm0399282", "Jörg Hube", "1943-11-22T00:00:00Z", "2009-06-19T00:00:00Z", null, "12")))
                .actors().get(0);

        assertEquals("2009-06-19", a.getDeathDate());
        assertNull(a.getTmdbId());
    }

    @Test
    public void skipsRowsThatCantBecomeAnIndexEntry() {
        ActorIndexParser.Result r = ActorIndexParser.parse(result(5,
                row("Q1", "nm1", "Valid", "1990-01-02T00:00:00Z", null, null, "5"),
                row("L2", "nm2", "Not an item id", "1990-01-02T00:00:00Z", null, null, "5"),
                row("Q3", "nm3", null, "1990-01-02T00:00:00Z", null, null, "5"),
                row("Q4", "nm4", "BCE date", "-0050-01-02T00:00:00Z", null, null, "5"),
                row("Q5", "nm5", "Impossible date", "1990-02-30T00:00:00Z", null, null, "5")));

        assertEquals(List.of("Q1"), r.actors().stream().map(Actor::getId).toList());
        assertEquals(4, r.skipped());
    }

    @Test
    public void anActorWithoutAnImdbIdIsIndexed() {
        // ADR-0046: the IMDb id is optional; a malformed one is dropped, the actor kept.
        ActorIndexParser.Result r = ActorIndexParser.parse(result(2,
                row("Q1", null, "No IMDb id", "1990-01-02T00:00:00Z", null, null, "5"),
                row("Q2", "tt0111161", "A title id", "1990-01-02T00:00:00Z", null, null, "5")));

        assertEquals(List.of("Q1", "Q2"), r.actors().stream().map(Actor::getId).toList());
        assertNull(r.actors().get(0).getImdbId());
        assertNull(r.actors().get(1).getImdbId());
        assertEquals(0, r.skipped());
    }

    @Test
    public void aRepeatedItemKeepsTheMoreNotableRow() {
        ActorIndexParser.Result r = ActorIndexParser.parse(result(2,
                row("Q11", "nm7", "Less notable", "1970-05-05T00:00:00Z", null, null, "6"),
                row("Q11", "nm7", "More notable", "1970-05-05T00:00:00Z", null, null, "40")));

        assertEquals(1, r.actors().size());
        assertEquals("More notable", r.actors().get(0).getName());
        assertEquals(1, r.skipped());
    }

    @Test(expected = ActorIndexParser.IncompleteResultException.class)
    public void truncatedBodyWithStackTraceIsRejected() {
        // Wikidata's query service answers HTTP 200, then cuts the JSON off and appends a
        // stack trace when a query times out mid-response (seen on 2026-09-30).
        String full = result(null, row("Q1", "nm1", "A", "1990-01-02T00:00:00Z", null, null, "5"));
        ActorIndexParser.parse(full.substring(0, full.length() - 20)
                + "\njava.util.concurrent.TimeoutException\n\tat org.eclipse.jetty...");
    }

    @Test(expected = ActorIndexParser.IncompleteResultException.class)
    public void rowCountDisagreeingWithDeclaredTotalIsRejected() {
        ActorIndexParser.parse(result(78876, row("Q1", "nm1", "A", "1990-01-02T00:00:00Z", null, null, "5")));
    }

    @Test(expected = ActorIndexParser.IncompleteResultException.class)
    public void errorPageIsRejected() {
        ActorIndexParser.parse("<html><body>502 Bad Gateway</body></html>");
    }

    @Test
    public void unknownFieldsAndNestedValuesAreSkipped() {
        String body = "{\"head\":{\"vars\":[\"p\"],\"link\":[]},\"extra\":[1,{\"a\":[2]}],"
                + "\"results\":{\"distinct\":false,\"bindings\":[{\"p\":{\"type\":\"uri\",\"value\":\"http://www.wikidata.org/entity/Q1\"},"
                + "\"imdb\":{\"type\":\"literal\",\"value\":\"nm1\",\"weird\":{\"x\":[1]}},"
                + "\"name\":{\"type\":\"literal\",\"value\":\"A B\"},"
                + "\"dob\":{\"type\":\"literal\",\"value\":\"1990-01-02T00:00:00Z\"},"
                + "\"links\":{\"type\":\"literal\",\"value\":\"5\"}}]}}";

        ActorIndexParser.Result r = ActorIndexParser.parse(body);

        assertEquals(1, r.actors().size());
        assertEquals("A B", r.actors().get(0).getName());
    }

    @Test
    public void metaBeforeResultsIsStillChecked() {
        String body = "{\"meta\":{\"result-size-total\":2},\"results\":{\"bindings\":["
                + row("Q1", "nm1", "A", "1990-01-02T00:00:00Z", null, null, "5") + "]}}";
        try {
            ActorIndexParser.parse(body);
            org.junit.Assert.fail("a declared total of 2 with 1 row must be rejected");
        } catch (ActorIndexParser.IncompleteResultException expected) {
            assertTrue(expected.getMessage().contains("declares 2"));
        }
    }

    @Test(expected = ActorIndexParser.IncompleteResultException.class)
    public void contentAfterTheResultIsRejected() {
        ActorIndexParser.parse(result(1, row("Q1", "nm1", "A", "1990-01-02T00:00:00Z", null, null, "5"))
                + "\njava.util.concurrent.TimeoutException");
    }

    @Test(expected = ActorIndexParser.IncompleteResultException.class)
    public void resultWithoutBindingsIsRejected() {
        ActorIndexParser.parse("{\"head\":{\"vars\":[]},\"results\":{}}");
    }

    @Test
    public void aLargeResultIsReadAsAStream() {
        // 100k rows (~25 MB of JSON) produced on the fly: the parser must consume it row by
        // row from the stream, never as one string. Holding it whole plus a tree of it would
        // cost several hundred MB.
        int n = 100_000;
        java.io.InputStream stream = new java.io.SequenceInputStream(java.util.Collections.enumeration(java.util.List.of(
                new java.io.ByteArrayInputStream("{\"results\":{\"bindings\":[".getBytes()),
                new java.io.InputStream() {
                    private int i;
                    private byte[] chunk = new byte[0];
                    private int pos;

                    @Override
                    public int read() {
                        if (pos == chunk.length) {
                            if (i == n) return -1;
                            String r = (i > 0 ? "," : "") + row("Q" + i, "nm" + i, "Actor " + i,
                                    "1990-01-02T00:00:00Z", null, null, "5");
                            chunk = r.getBytes();
                            pos = 0;
                            i++;
                        }
                        return chunk[pos++];
                    }
                },
                new java.io.ByteArrayInputStream(("]},\"meta\":{\"result-size-total\":" + n + "}}").getBytes()))));

        ActorIndexParser.Result r = ActorIndexParser.parse(stream);

        assertEquals(n, r.rows());
        assertEquals(n, r.actors().size());
    }

    @Test
    public void isoDateHandlesTheXsdForm() {
        assertEquals("1968-09-28", ActorIndexParser.isoDate("1968-09-28T00:00:00Z"));
        assertNull(ActorIndexParser.isoDate("1968"));
        assertNull(ActorIndexParser.isoDate(null));
    }

    @Test
    public void queryCarriesTheThresholdAndTheQleverCast() {
        String q = WikidataActorQuery.build(12);

        assertTrue(q.contains("xsd:integer(?linkCount) >= 12"));
        assertTrue(q.contains("GROUP BY ?p"));
        assertTrue(q.contains("OPTIONAL { ?p wdt:P345 ?imdbId . FILTER(STRSTARTS(?imdbId, \"nm\")) }"));
    }

    @Test
    public void queryFallsBackToTheMulLabel() {
        String q = WikidataActorQuery.build(5);

        assertTrue(q.contains("LANG(?mulLabel) = \"mul\""));
        assertTrue(q.contains("COALESCE(?enLabel, ?mulLabel)"));
    }
}
