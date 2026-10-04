package readapi.domain.model;

/** How an article relates to an actor (ADR-0039). */
public enum Role {
    /** Named in the headline: the article is about them. */
    SUBJECT,
    /** Named only in the summary. */
    MENTIONED
}
