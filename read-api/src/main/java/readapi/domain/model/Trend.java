package readapi.domain.model;

/**
 * An actor's presence in the news over a period (ADR-0051): articles about them (named in
 * the headline) and articles mentioning them. Being the subject counts double in the score.
 */
public record Trend(String actorId, int about, int mentions) {

    public int score() {
        return 2 * about + mentions;
    }
}
