package com.newsreel.common.model;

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
        Actor sent = Actor.fromIndex("Q132616", "nm0915208", "Naomi Watts", "1968-09-28", null, 97, "3489");

        Actor received = Actor.fromJson(sent.toJson());

        assertEquals("Q132616", received.getId());
        assertEquals("nm0915208", received.getImdbId());
        assertEquals("Naomi Watts", received.getName());
        assertEquals("1968-09-28", received.getBirthDate());
        assertNull(received.getDeathDate());
        assertEquals(Integer.valueOf(97), received.getSitelinks());
        assertEquals("3489", received.getTmdbId());
    }

    @Test
    public void wireFieldNames() {
        JSONObject json = new JSONObject(Actor.fromIndex("i", "m", "n", "bd", "dd", 7, "t").toJson());

        assertEquals("i", json.getString("id"));
        assertEquals("n", json.getString("name"));
        assertEquals("bd", json.getString("birthDate"));
        assertEquals("m", json.getString("imdbId"));
        assertEquals("dd", json.getString("deathDate"));
        assertEquals(7, json.getInt("sitelinks"));
        assertEquals("t", json.getString("tmdbId"));
        assertEquals(7, json.length());
    }

    @Test
    public void descriptionAndImageRoundTripUnderTheirWireNames() {
        Actor sent = Actor.fromIndex("Q2263", "nm0000158", "Tom Hanks", "1956-07-09", null, 135, "31")
                .withDetails("American actor and film producer (born 1956)", "Tom Hanks 2022.jpg");

        JSONObject json = new JSONObject(sent.toJson());
        assertEquals("American actor and film producer (born 1956)", json.getString("description"));
        assertEquals("Tom Hanks 2022.jpg", json.getString("image"));

        Actor received = Actor.fromJson(sent.toJson());
        assertEquals("American actor and film producer (born 1956)", received.getDescription());
        assertEquals("Tom Hanks 2022.jpg", received.getImage());
        // Records written before these fields existed still decode, with both null.
        Actor older = Actor.fromJson(Actor.fromIndex("Q1", null, "n", "1990-01-02", null, 5, null).toJson());
        assertNull(older.getDescription());
        assertNull(older.getImage());
    }

    @Test(expected = JSONException.class)
    public void missingRequiredFieldIsRejected() {
        // org.json drops null values on put, so a null required field is absent on the wire.
        Actor.fromJson(new Actor("i", null, "bd").toJson());
    }

    @Test
    public void missingOptionalFieldsComeBackNull() {
        Actor actor = Actor.fromJson(new Actor("i", "n", "bd").toJson());

        assertNull(actor.getImdbId());
        assertNull(actor.getDeathDate());
        assertNull(actor.getSitelinks());
        assertNull(actor.getTmdbId());
    }

    @Test
    public void unknownFieldsAreIgnored() {
        // A field the codec doesn't know (e.g. one added by a newer producer, or the
        // wikidataId of records written before ADR-0046) is ignored, not rejected.
        Actor actor = Actor.fromJson("{\"id\":\"Q23844\",\"name\":\"George Clooney\",\"birthDate\":\"1961-05-06\","
                + "\"wikidataId\":\"Q23844\",\"gender\":\"male\"}");

        assertEquals("George Clooney", actor.getName());
        assertNull(actor.getImdbId());
        assertNull(actor.getSitelinks());
    }
}
