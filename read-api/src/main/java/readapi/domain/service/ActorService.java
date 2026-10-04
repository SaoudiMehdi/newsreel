package readapi.domain.service;

import readapi.domain.model.ActorProfile;
import readapi.domain.model.Article;
import readapi.domain.model.NewsLink;
import readapi.domain.model.NewsPage;
import readapi.domain.model.Role;
import readapi.domain.port.ActorReadStore;

import java.time.Clock;
import java.time.Instant;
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
     * @param before only links published strictly before this, or null from the newest
     */
    public NewsPage news(String actorId, Role role, int limit, Instant before) {
        List<NewsLink> page = new ArrayList<>();
        for (NewsLink link : store.news(actorId, role == null ? limit : ROLE_FILTER_WINDOW, before)) {
            if (role == null || role == link.role()) page.add(link);
            if (page.size() == limit) break;
        }
        Instant next = page.size() == limit ? page.get(page.size() - 1).publishedAt() : null;
        return new NewsPage(page, next);
    }

    public Optional<Article> article(String id) {
        return store.findArticle(id);
    }
}
