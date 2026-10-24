import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class FeedPollerSourceTest {

    @Test
    public void aFeedIsNamedAfterItsHostWithoutWww() {
        assertEquals("variety.com", FeedPoller.sourceName("https://variety.com/feed/"));
        assertEquals("hollywoodreporter.com", FeedPoller.sourceName("https://www.hollywoodreporter.com/feed/"));
    }

    @Test
    public void bbcStoriesCarryTheCreditTheBbcAsksFor() {
        // "The attribution text should read "BBC News" or "bbc.co.uk/news"" (ADR-0083)
        assertEquals("bbc.co.uk/news",
                FeedPoller.sourceName("https://feeds.bbci.co.uk/news/entertainment_and_arts/rss.xml"));
    }
}
