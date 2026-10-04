package readapi.domain.model;

import java.time.Instant;
import java.util.List;

/**
 * One page of an actor's news, newest first.
 *
 * @param next the {@code before} value that fetches the next page, or null on the last page
 */
public record NewsPage(List<NewsLink> news, Instant next) {}
