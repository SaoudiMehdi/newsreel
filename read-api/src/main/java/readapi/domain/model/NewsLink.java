package readapi.domain.model;

import java.time.Instant;

/**
 * An article as linked to one actor. {@code role} is null on links stored before roles
 * existed (ADR-0039); {@code publishedAt} is null if it couldn't be parsed.
 */
public record NewsLink(String newsId, Instant publishedAt, String title, String link, String source, Role role) {

    public boolean isSubject() {
        return role == Role.SUBJECT;
    }
}
