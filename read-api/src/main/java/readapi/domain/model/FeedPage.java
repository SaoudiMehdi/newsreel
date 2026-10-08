package readapi.domain.model;

import java.time.Instant;
import java.util.List;

/** A page of the feed, newest first; {@code next} is the {@code before} of the next page, or null on the last. */
public record FeedPage(List<FeedItem> items, Instant next) {}
