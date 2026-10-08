import com.newsreel.common.model.Article;
import org.junit.Test;

import java.time.Instant;

import static org.junit.Assert.assertEquals;

/**
 * ADR-0056: an article keeps the time it was first stored under, because publishedAt is part
 * of the news_by_actor and news_by_day keys and a new time would add rows instead of
 * upserting them.
 */
public class NewsMatcherPublishedAtTest {

    private static final long RECORD_TIME = Instant.parse("2026-10-08T12:34:56.789Z").toEpochMilli();

    private static Article article(String publishedAt) {
        return Article.of("https://example.com/a", "Title", "Summary", "variety.com", publishedAt);
    }

    @Test
    public void theFirstStoredTimeWins() {
        // A re-published copy: undated after a restart, or an Atom entry whose <updated> changed.
        assertEquals("2026-10-01T08:00:00Z", NewsMatcher.publishedAt("2026-10-01T08:00:00Z", article(null), RECORD_TIME));
        assertEquals("2026-10-01T08:00:00Z",
                NewsMatcher.publishedAt("2026-10-01T08:00:00Z", article("2026-10-05T09:00:00Z"), RECORD_TIME));
    }

    @Test
    public void aNewArticleUsesItsOwnTime() {
        assertEquals("2026-10-05T09:00:00Z", NewsMatcher.publishedAt(null, article("2026-10-05T09:00:00Z"), RECORD_TIME));
    }

    @Test
    public void aNewUndatedArticleUsesTheRecordTimeToTheSecond() {
        assertEquals("2026-10-08T12:34:56Z", NewsMatcher.publishedAt(null, article(null), RECORD_TIME));
    }
}
