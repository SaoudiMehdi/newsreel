package com.newsreel.common.model;

import com.newsreel.common.contract.ArticleFields;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * One article from an entertainment feed: the NewsTopic wire model (ADR-0033). Only what the
 * feed itself publishes is kept (title, summary, link), never the article body.
 *
 * The id is derived from the link, so the same article polled twice has the same key and
 * the same Cassandra rows.
 *
 * @param publishedAt ISO-8601 UTC ({@code 2026-09-30T18:05:00Z}), or null if the feed gave none
 * @param summary     the feed's description with HTML stripped; may be empty
 */
public record Article(String id, String link, String title, String summary, String source, String publishedAt) {

    public static Article of(String link, String title, String summary, String source, String publishedAt) {
        return new Article(idFor(link), link, title, summary, source, publishedAt);
    }

    /** SHA-256 of the link, hex-encoded. */
    public static String idFor(String link) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(link.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    /** Serialises to the NewsTopic wire format. Null fields are omitted (org.json semantics). */
    public String toJson() {
        JSONObject json = new JSONObject();
        json.put(ArticleFields.ID, id);
        json.put(ArticleFields.LINK, link);
        json.put(ArticleFields.TITLE, title);
        json.put(ArticleFields.SUMMARY, summary);
        json.put(ArticleFields.SOURCE, source);
        json.put(ArticleFields.PUBLISHED_AT, publishedAt);
        return json.toString();
    }

    /**
     * Parses a NewsTopic record. {@code id}, {@code link} and {@code title} are required
     * (a missing one throws {@link org.json.JSONException}); the rest are optional.
     */
    public static Article fromJson(String json) {
        JSONObject o = new JSONObject(json);
        return new Article(
                o.getString(ArticleFields.ID),
                o.getString(ArticleFields.LINK),
                o.getString(ArticleFields.TITLE),
                o.optString(ArticleFields.SUMMARY, ""),
                o.has(ArticleFields.SOURCE) ? o.getString(ArticleFields.SOURCE) : null,
                o.has(ArticleFields.PUBLISHED_AT) ? o.getString(ArticleFields.PUBLISHED_AT) : null);
    }
}
