package readapi.domain.service;

import readapi.domain.model.ActorProfile;
import readapi.domain.model.Article;
import readapi.domain.model.NewsLink;
import readapi.domain.model.NewsPage;
import readapi.domain.model.PageCursor;
import readapi.domain.model.Role;
import readapi.domain.port.ActorReadStore;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** One actor, their news, and single articles (ADR-0043). Plain Java, no framework. */
public class ActorService {

    /** Links read when filtering by role, since the role isn't part of the table's key. */
    static final int ROLE_FILTER_WINDOW = 500;

    private final ActorReadStore store;
    private final Clock clock;

    public ActorService(ActorReadStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public Optional<ActorProfile> profile(String actorId) {
        LocalDate today = LocalDate.now(clock);
        return store.findActor(actorId).map(a -> new ActorProfile(a, a.ageOn(today)));
    }

    /**
     * An actor's news, newest first.
     *
     * @param role   only this role, or null for all
     * @param before the cursor where the previous page ended, or null from the newest (ADR-0056)
     */
    public NewsPage news(String actorId, Role role, int limit, PageCursor before) {
        int read = role == null ? limit : ROLE_FILTER_WINDOW;
        List<NewsLink> links = store.news(actorId, read, before);
        List<NewsLink> page = new ArrayList<>();
        NewsLink last = null;   // the last link looked at: the next page starts after it
        for (NewsLink link : links) {
            last = link;
            if (role == null || role == link.role()) page.add(link);
            if (page.size() == limit) break;
        }
        // More may follow when the page is full, or when a role filter used its whole window
        // without filling the page: older links of that role may still exist.
        boolean more = page.size() == limit || links.size() == read;
        return new NewsPage(page, more && last != null ? PageCursor.after(last.publishedAt(), last.newsId()) : null);
    }

    public Optional<Article> article(String id) {
        return store.findArticle(id);
    }
}
