package readapi.domain.model;

import java.time.Instant;

/** A matched article: what the feed published (title, summary, link), never the body. */
public record Article(String id, String title, String summary, String link, String source, Instant publishedAt) {}
