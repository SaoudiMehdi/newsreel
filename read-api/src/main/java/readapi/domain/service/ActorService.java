package readapi.domain.service;

import readapi.domain.model.Activity;
import readapi.domain.model.ActorProfile;
import readapi.domain.model.Article;
import readapi.domain.model.NewsLink;
import readapi.domain.model.NewsPage;
import readapi.domain.model.PageCursor;
import readapi.domain.model.Reply;
import readapi.domain.model.Role;
import readapi.domain.port.ActorReadStore;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/** One actor, their news, and single articles (ADR-0043). Plain Java, no framework. */
public class ActorService {

    /** Links read when filtering by role, since the role isn't part of the table's key. */
    static final int ROLE_FILTER_WINDOW = 500;

    private final ActorReadStore store;
    private final Clock clock;
    private final Function<String, Optional<Reply>> replies;

    public ActorService(ActorReadStore store, Clock clock) {
        this(store, clock, id -> Optional.empty());
    }

    /** @param replies a person's published reply, if any (ADR-0077) */
    public ActorService(ActorReadStore store, Clock clock, Function<String, Optional<Reply>> replies) {
        this.store = store;
        this.clock = clock;
        this.replies = replies;
    }

    public Optional<ActorProfile> profile(String actorId) {
        LocalDate today = LocalDate.now(clock);
        return store.findActor(actorId)
                .map(a -> new ActorProfile(a, a.ageOn(today), replies.apply(a.id()).orElse(null)));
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

    /** Links read per page when counting activity. */
    static final int ACTIVITY_PAGE = 500;
    /** Most links counted for one activity: more than any actor gets in 90 days. */
    static final int MAX_ACTIVITY_LINKS = 10_000;

    /**
     * The actor's stories per UTC day over the last {@code days} days, today included (ADR-0077):
     * their news read newest first, page after page, until a story older than the first day.
     * Every story counts, not only the latest hundred a news page holds.
     */
    public Activity activity(String actorId, int days) {
        LocalDate to = LocalDate.now(clock);
        LocalDate from = to.minusDays(days - 1L);
        Instant start = from.atStartOfDay(ZoneOffset.UTC).toInstant();
        int[] counts = new int[days];
        PageCursor cursor = null;
        for (int read = 0; read < MAX_ACTIVITY_LINKS; ) {
            List<NewsLink> page = store.news(actorId, ACTIVITY_PAGE, cursor);
            read += page.size();
            boolean past = false;
            for (NewsLink link : page) {
                if (link.publishedAt() == null) continue;
                if (link.publishedAt().isBefore(start)) {
                    past = true;
                    break;
                }
                long i = ChronoUnit.DAYS.between(from, LocalDate.ofInstant(link.publishedAt(), ZoneOffset.UTC));
                if (i < days) counts[(int) i]++;   // a story dated in the future isn't counted
            }
            NewsLink last = page.isEmpty() ? null : page.get(page.size() - 1);
            if (past || page.size() < ACTIVITY_PAGE || last.publishedAt() == null) break;
            cursor = PageCursor.after(last.publishedAt(), last.newsId());
        }
        return new Activity(from, to, Arrays.stream(counts).boxed().toList());
    }

    public Optional<Article> article(String id) {
        return store.findArticle(id);
    }
}
