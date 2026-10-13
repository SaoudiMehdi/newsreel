package readapi.domain.model;

import java.time.Instant;
import java.util.List;

/**
 * One page of every indexed actor's id, most notable first (ADR-0073): what the site's
 * sitemap lists. {@code pages} is how many pages of this size there are; {@code asOf} is
 * when the index was built.
 */
public record ActorIdPage(List<String> ids, int page, int pages, int total, Instant asOf) {}
