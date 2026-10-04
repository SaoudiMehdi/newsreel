package readapi.domain.model;

/** An actor with their age as of today (UTC). */
public record ActorProfile(Actor actor, Integer age) {}
