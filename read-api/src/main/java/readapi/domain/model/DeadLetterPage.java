package readapi.domain.model;

import java.util.List;

/**
 * The newest dead letters.
 *
 * @param retained how many dead letters DeadLetterTopic holds in all (kept 30 days), before any filter
 * @param letters  the newest ones matching the filter, newest first
 */
public record DeadLetterPage(long retained, List<DeadLetter> letters) {}
