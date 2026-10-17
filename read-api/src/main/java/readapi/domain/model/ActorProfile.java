package readapi.domain.model;

/**
 * An actor with their age as of today (UTC), and their published reply, if any (ADR-0077).
 *
 * @param reply null when they haven't replied
 */
public record ActorProfile(Actor actor, Integer age, Reply reply) {}
