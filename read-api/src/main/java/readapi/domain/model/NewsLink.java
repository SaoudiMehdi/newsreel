package readapi.domain.model;

import java.time.Instant;

/**
 * An article as linked to one actor. {@code role} is null on links stored before roles
 * existed (ADR-0039); {@code publishedAt} is null if it couldn't be parsed. {@code summary} is a
 * standfirst of at most 240 characters (ADR-0061), null on links stored before it.
 */
public record NewsLink(String newsId, Instant publishedAt, String title, String link, String source, Role role,
                       String summary) {

    /** Without a summary. */
    public NewsLink(String newsId, Instant publishedAt, String title, String link, String source, Role role) {
        this(newsId, publishedAt, title, link, source, role, null);
    }


    public boolean isSubject() {
        return role == Role.SUBJECT;
    }
}
