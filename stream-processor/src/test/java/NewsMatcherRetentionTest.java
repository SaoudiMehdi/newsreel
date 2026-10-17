import org.junit.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.Assert.assertEquals;

/** ADR-0077: news rows expire two years after the article's publication. */
public class NewsMatcherRetentionTest {

    private static final Instant NOW = Instant.parse("2026-10-17T12:00:00Z");
    private static final int FULL = (int) NewsMatcher.RETENTION.toSeconds();

    @Test
    public void aFreshArticleIsKeptTheWholeRetention() {
        assertEquals(FULL, NewsMatcher.ttlSeconds("2026-10-17T12:00:00Z", NOW));
    }

    @Test
    public void anOlderOneIsKeptOnlyWhatIsLeft() {
        int ttl = NewsMatcher.ttlSeconds("2026-10-07T12:00:00Z", NOW);

        assertEquals(FULL - Duration.ofDays(10).toSeconds(), ttl);
    }

    @Test
    public void anOffsetDateIsReadAsTheSameInstant() {
        assertEquals(NewsMatcher.ttlSeconds("2026-10-07T12:00:00Z", NOW),
                NewsMatcher.ttlSeconds("2026-10-07T14:00:00+02:00", NOW));
    }

    @Test
    public void anArticleOlderThanTheRetentionIsNotStored() {
        assertEquals(0, NewsMatcher.ttlSeconds("2024-10-01T00:00:00Z", NOW));
    }

    @Test
    public void aFutureOrUnreadableDateGetsTheWholeRetention() {
        assertEquals(FULL, NewsMatcher.ttlSeconds("2027-01-01T00:00:00Z", NOW));
        assertEquals(FULL, NewsMatcher.ttlSeconds("not a date", NOW));
    }
}
