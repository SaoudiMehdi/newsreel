package feed;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SeenArticlesTest {

    @Test
    public void firstSightingOnly() {
        SeenArticles seen = new SeenArticles(10);

        assertTrue(seen.markNew("a"));
        assertFalse(seen.markNew("a"));
    }

    @Test
    public void boundedLeastRecentlySeenIsForgotten() {
        SeenArticles seen = new SeenArticles(2);
        seen.markNew("a");
        seen.markNew("b");
        seen.markNew("a"); // "a" seen again: now more recent than "b"
        seen.markNew("c"); // evicts "b"

        assertFalse(seen.markNew("a"));
        assertTrue("evicted, so treated as new again", seen.markNew("b"));
    }
}
