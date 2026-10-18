package readapi.domain.model;

/** A film or series an actor is cast in (Wikidata P161, ADR-0080); {@code year} can be null. */
public record Work(String id, String title, Integer year) {}
