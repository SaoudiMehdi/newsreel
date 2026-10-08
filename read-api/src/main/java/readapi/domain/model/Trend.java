package readapi.domain.model;

/**
 * An actor's presence in the news over a period (ADR-0051): articles about them (named in
 * the headline) and articles mentioning them, and the trending score built from them
 * (ADR-0055): recent articles weigh more, and an actor's usual amount of news weighs less.
 */
public record Trend(String actorId, int about, int mentions, double score) {}
