package readapi.domain.model;

/**
 * An actor named in the same articles as another (ADR-0063).
 *
 * @param together how many articles name both, over the related-actors window
 */
public record Related(String actorId, int together) {}
