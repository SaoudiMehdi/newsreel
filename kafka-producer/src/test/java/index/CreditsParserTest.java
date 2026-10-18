package index;

import com.newsreel.common.model.Actor;
import org.json.JSONArray;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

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
