package com.newsreel.common.model;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;

public class ArticleWireFormatTest {

    private static final String LINK = "https://variety.com/2026/film/news/example-1236000000/";

    @Test
    public void roundTrip() {
        Article sent = Article.of(LINK, "Headline", "Summary text", "variety.com", "2026-09-30T18:05:00Z");

        assertEquals(sent, Article.fromJson(sent.toJson()));
    }

    @Test
    public void idIsAStableHashOfTheLink() {
        assertEquals(64, Article.idFor(LINK).length());
        assertEquals(Article.idFor(LINK), Article.of(LINK, "Another title", "", null, null).id());
        assertNotEquals(Article.idFor(LINK), Article.idFor(LINK + "?x"));
    }

    @Test
    public void wireFieldNames() {
        JSONObject json = new JSONObject(new Article("i", "l", "t", "s", "src", "p").toJson());

        assertEquals("i", json.getString("id"));
        assertEquals("l", json.getString("link"));
        assertEquals("t", json.getString("title"));
        assertEquals("s", json.getString("summary"));
        assertEquals("src", json.getString("source"));
        assertEquals("p", json.getString("publishedAt"));
        assertEquals(6, json.length());
    }

    @Test
    public void optionalFields() {
        Article a = Article.fromJson(new Article("i", "l", "t", null, null, null).toJson());

        assertEquals("", a.summary());
        assertNull(a.source());
        assertNull(a.publishedAt());
    }

    @Test(expected = JSONException.class)
    public void titleIsRequired() {
        Article.fromJson(new Article("i", "l", null, "s", null, null).toJson());
    }
}
