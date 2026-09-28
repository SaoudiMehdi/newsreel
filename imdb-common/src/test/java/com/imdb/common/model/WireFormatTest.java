package com.imdb.common.model;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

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
    public void actorRoundTrip() {
        Actor sent = new Actor("nm0000123", "George Clooney", "1961-05-06", "Lexington, Kentucky, USA", "male");

        Actor received = Actor.fromJson(sent.toJson());

        assertEquals(sent.getId(), received.getId());
        assertEquals(sent.getName(), received.getName());
        assertEquals(sent.getBirthDate(), received.getBirthDate());
        assertEquals(sent.getBirthPlace(), received.getBirthPlace());
        assertEquals(sent.getGender(), received.getGender());
    }

    @Test
    public void newsRoundTrip() {
        News sent = new News("Body text", "Headline", "ni64829581", "https://example.org/a",
                "2026-09-28T10:15:00Z", "nm0000123");

        News received = News.fromJson(sent.toJson());

        assertEquals(sent.getBody(), received.getBody());
        assertEquals(sent.getHead(), received.getHead());
        assertEquals(sent.getId(), received.getId());
        assertEquals(sent.getLink(), received.getLink());
        assertEquals(sent.getPublishTime(), received.getPublishTime());
        assertEquals(sent.getIdActor(), received.getIdActor());
    }

    @Test
    public void actorWireFieldNames() {
        JSONObject json = new JSONObject(new Actor("i", "n", "bd", "bp", "g").toJson());

        assertEquals("i", json.getString("id"));
        assertEquals("n", json.getString("name"));
        assertEquals("bd", json.getString("birthDate"));
        assertEquals("bp", json.getString("birthPlace"));
        assertEquals("g", json.getString("gender"));
        assertEquals(5, json.length());
    }

    @Test
    public void newsWireFieldNames() {
        JSONObject json = new JSONObject(new News("b", "h", "i", "l", "p", "a").toJson());

        assertEquals("b", json.getString("body"));
        assertEquals("h", json.getString("head"));
        assertEquals("i", json.getString("id"));
        assertEquals("l", json.getString("link"));
        assertEquals("p", json.getString("publishTime"));
        assertEquals("a", json.getString("id_actor"));
        assertEquals(6, json.length());
    }

    @Test(expected = JSONException.class)
    public void missingFieldIsRejected() {
        // org.json drops null values on put, so an Actor with a null field produces a
        // record the consumer can't parse. Pinned here so the behaviour is visible.
        Actor.fromJson(new Actor("i", "n", "bd", "bp", null).toJson());
    }
}
