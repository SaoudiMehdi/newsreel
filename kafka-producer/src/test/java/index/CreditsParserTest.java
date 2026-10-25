package index;

import com.newsreel.common.model.Actor;
import org.json.JSONArray;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** ADR-0080: an actor's three best-known works and awards, from QLever's answer. */
public class CreditsParserTest {

    private static final String E = "http://www.wikidata.org/entity/";

    private static String work(String q, String title, String year, int links) {
        return E + q + "\u001E" + title + "\u001E" + year + "\u001E" + links;
    }

    private static String award(String q, String label, int links) {
        return E + q + "\u001E" + label + "\u001E" + links;
    }

    private static String answer(String actor, String entries) {
        return "{\"head\":{\"vars\":[\"p\",\"entries\"]},\"results\":{\"bindings\":[{\"p\":{\"type\":\"uri\",\"value\":\""
                + E + actor + "\"},\"entries\":{\"type\":\"literal\",\"value\":"
                + org.json.JSONObject.quote(entries) + "}}]}}";
    }

    @Test
    public void theThreeBestKnownWorksComeFirst() {
        String entries = String.join("\u001F",
                work("Q1", "Small Film", "2001", 21), work("Q2", "Interstellar", "2014", 90),
                work("Q3", "Alice | Wonderland", "2010", 70), work("Q4", "Brokeback Mountain", "", 80));

        Map<String, String> works = CreditsParser.knownFor(new ByteArrayInputStream(
                answer("Q36301", entries).getBytes(StandardCharsets.UTF_8)));

        JSONArray top = new JSONArray(works.get("Q36301"));
        assertEquals(3, top.length());
        assertEquals("Interstellar", top.getJSONObject(0).getString("title"));
        assertEquals(2014, top.getJSONObject(0).getInt("year"));
        assertTrue("no year is null", top.getJSONObject(1).isNull("year"));
        assertEquals("a | in a title is kept", "Alice | Wonderland", top.getJSONObject(2).getString("title"));
    }

    @Test
    public void worksCitedInAwardsThenNotableWorksComeBeforeBetterKnownCameos() {
        // Stallone: Men in Black has more sitelinks than Rambo, but he is only glimpsed in it
        // (ADR-0084). Rocky is cited in his nominations; First Blood is a notable work.
        String entries = String.join("\u001F",
                work("Q51416", "Men in Black", "1997", 120), work("Q2", "Guardians Vol. 2", "2017", 110),
                work("Q4", "First Blood", "1982", 60), work("Q3", "Rocky", "1976", 50));

        Map<String, String> works = CreditsParser.knownFor(
                new ByteArrayInputStream(answer("Q40026", entries).getBytes(StandardCharsets.UTF_8)),
                Map.of("Q40026", Set.of("Q3")), Map.of("Q40026", Set.of("Q3", "Q4")));

        JSONArray top = new JSONArray(works.get("Q40026"));
        assertEquals("cited in an award or nomination", "Rocky", top.getJSONObject(0).getString("title"));
        assertEquals("a notable work", "First Blood", top.getJSONObject(1).getString("title"));
        assertEquals("then the best known", "Men in Black", top.getJSONObject(2).getString("title"));
    }

    @Test
    public void awardsGivenForAWorkComeBeforeHonours() {
        // Brad Pitt: Time 100 has more sitelinks than his Oscar for a role (ADR-0084)
        String entries = String.join("\u001F",
                award("Q1", "Time 100", 150), award("Q2", "Academy Award for Best Supporting Actor", 90));

        Map<String, String> awards = CreditsParser.awards(
                new ByteArrayInputStream(answer("Q35332", entries).getBytes(StandardCharsets.UTF_8)),
                Map.of("Q35332", Set.of("Q2")));

        JSONArray top = new JSONArray(awards.get("Q35332"));
        assertEquals("Academy Award for Best Supporting Actor", top.getJSONObject(0).getString("label"));
        assertEquals("Time 100", top.getJSONObject(1).getString("label"));
    }

    @Test
    public void itemsAreReadPerActor() {
        String entries = E + "Q3" + "\u001F" + E + "Q4" + "\u001F" + "not an item";

        Map<String, Set<String>> items = CreditsParser.itemsPerActor(new ByteArrayInputStream(
                answer("Q40026", entries).getBytes(StandardCharsets.UTF_8)));

        assertEquals(Set.of("Q3", "Q4"), items.get("Q40026"));
    }

    @Test
    public void awardsKeepTheirLabelAndADuplicateItemOnce() {
        String best = CreditsParser.best(String.join("\u001F",
                E + "Q9\u001EAcademy Award for Best Actress\u001E64",
                E + "Q9\u001EOscar for Best Actress\u001E64",
                E + "Q8\u001EGolden Globe\u001E37", "garbage"), false);

        JSONArray awards = new JSONArray(best);
        assertEquals(2, awards.length());
        assertEquals("Academy Award for Best Actress", awards.getJSONObject(0).getString("label"));
        assertNull(CreditsParser.best("garbage\u001Fmore", false));
    }

    @Test
    public void aTruncatedAnswerPublishesNothing() {
        try {
            CreditsParser.awards(new ByteArrayInputStream("{\"results\":{\"bindings\":[{\"p\"".getBytes(StandardCharsets.UTF_8)));
            fail("a truncated answer was accepted");
        } catch (ActorIndexParser.IncompleteResultException expected) {
            // nothing published
        }
    }

    @Test
    public void creditsSurviveTheTopicWithTheSameFingerprint() {
        // Read back from ActorTopic, an actor must look unchanged, or every sync republishes it
        Actor actor = Actor.fromIndex("Q36301", "nm0004266", "Anne Hathaway", "1982-11-12", null, 120, null)
                .withCredits("[{\"title\":\"Interstellar\",\"id\":\"Q2\",\"year\":2014}]", "[{\"id\":\"Q9\",\"label\":\"Oscar\"}]");

        Actor back = Actor.fromJson(actor.toJson());

        assertEquals(actor.getKnownFor(), back.getKnownFor());
        assertEquals(actor.getAwards(), back.getAwards());
        assertEquals(IndexDelta.fingerprint(actor), IndexDelta.fingerprint(back));
    }
}
