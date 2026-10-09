package readapi.domain.model;

import java.time.Instant;
import java.util.List;

/**
 * One matched article in the cross-actor feed (ADR-0051), with the actors it names, subjects
 * first. Actors are ids and roles; names are resolved from the search index when shown.
 * {@code summary} is a standfirst of at most 240 characters (ADR-0061), null on older rows.
 */
public record FeedItem(String newsId, Instant publishedAt, String title, String link, String source,
                       List<ActorRef> actors, String summary) {

    /** Without a summary. */
    public FeedItem(String newsId, Instant publishedAt, String title, String link, String source, List<ActorRef> actors) {
        this(newsId, publishedAt, title, link, source, actors, null);
    }


    /** An actor named in an article, and how: in the headline (subject) or only the summary. */
    public record ActorRef(String id, Role role) {}
}
