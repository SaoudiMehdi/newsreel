package com.imdb.common.model;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * ADR-0024: the producer writes with {@code toJson()} and the consumers read with
 * {@code fromJson()}, so a round trip here is the real producer → consumer path.
 *
 * The golden tests pin the literal field names. The round trip alone would still pass
 * if a constant's value were changed, but records already on the topic (and any producer
 * still running the old build) would then stop parsing.
 */
public class WireFormatTest {

    @Test
    public void indexEntryRoundTrip() {
        Actor sent = Actor.fromIndex("nm0915208", "Q132616", "Naomi Watts", "1968-09-28", null, 97, "3489");

        Actor received = Actor.fromJson(sent.toJson());

        assertEquals("nm0915208", received.getId());
        assertEquals("Q132616", received.getWikidataId());
        assertEquals("Naomi Watts", received.getName());
        assertEquals("1968-09-28", received.getBirthDate());
        assertNull(received.getDeathDate());
        assertEquals(Integer.valueOf(97), received.getSitelinks());
        assertEquals("3489", received.getTmdbId());
    }

    @Test
    public void wireFieldNames() {
        JSONObject json = new JSONObject(Actor.fromIndex("i", "q", "n", "bd", "dd", 7, "t").toJson());

        assertEquals("i", json.getString("id"));
        assertEquals("n", json.getString("name"));
        assertEquals("bd", json.getString("birthDate"));
        assertEquals("q", json.getString("wikidataId"));
        assertEquals("dd", json.getString("deathDate"));
        assertEquals(7, json.getInt("sitelinks"));
        assertEquals("t", json.getString("tmdbId"));
        assertEquals(7, json.length());
    }

    @Test(expected = JSONException.class)
    public void missingRequiredFieldIsRejected() {
        // org.json drops null values on put, so a null required field is absent on the wire.
        Actor.fromJson(new Actor("i", null, "bd").toJson());
    }

    @Test
    public void missingOptionalFieldsComeBackNull() {
        Actor actor = Actor.fromJson(new Actor("i", "n", "bd").toJson());

        assertNull(actor.getWikidataId());
        assertNull(actor.getDeathDate());
        assertNull(actor.getSitelinks());
        assertNull(actor.getTmdbId());
    }

    @Test
    public void oldImdb8RecordStillParses() {
        // Records the imdb8 producer left in ActorTopic carry birthPlace / gender, which
        // the codec no longer knows; they're ignored rather than rejected.
        Actor actor = Actor.fromJson("{\"id\":\"nm0000123\",\"name\":\"George Clooney\",\"birthDate\":\"1961-05-06\","
                + "\"birthPlace\":\"Lexington, Kentucky, USA\",\"gender\":\"male\"}");

        assertEquals("George Clooney", actor.getName());
        assertNull(actor.getSitelinks());
    }
}
