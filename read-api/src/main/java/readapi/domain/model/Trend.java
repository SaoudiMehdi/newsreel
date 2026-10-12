package readapi.domain.model;

import java.util.List;

/**
 * An actor's presence in the news over a period (ADR-0051): articles about them (named in
 * the headline) and articles mentioning them, and the trending score built from them
 * (ADR-0055): recent articles weigh more, and an actor's usual amount of news weighs less.
 *
 * @param daily        articles naming the actor on each day of the period, oldest first: the
 *                     sparkline (ADR-0063)
 * @param previousRank the actor's rank in the period ending a day earlier, or null if they
 *                     weren't trending then (ADR-0063)
 * @param headline     the newest article of the period about the actor, else the newest that
 *                     mentions them: why they're trending (ADR-0070)
 */
public record Trend(String actorId, int about, int mentions, double score, List<Integer> daily,
                    Integer previousRank, FeedItem headline) {}
