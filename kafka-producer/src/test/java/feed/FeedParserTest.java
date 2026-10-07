package feed;

import com.newsreel.common.model.Article;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class FeedParserTest {

    private static final Instant FETCHED = Instant.parse("2026-09-30T20:00:00Z");

    private static List<Article> parse(String xml) throws Exception {
        return FeedParser.parse("example.com", xml.getBytes(StandardCharsets.UTF_8), FETCHED);
    }

    @Test
    public void rssItemWithHtmlInCdata() throws Exception {
        // Shape of a WordPress feed (Variety, Deadline, ...): HTML and entities inside CDATA.
        List<Article> a = parse("""
                <?xml version="1.0" encoding="UTF-8"?>
                <rss version="2.0"><channel><title>Channel title, not an item</title>
                  <item>
                    <title><![CDATA[Florence Pugh&#8217;s &#8216;Avengers&#8217; Stunt Double]]></title>
                    <link>https://example.com/story-1/</link>
                    <pubDate>Wed, 30 Sep 2026 18:05:12 +0000</pubDate>
                    <description><![CDATA[<p>Alan Cumming says&nbsp;he &amp; Pugh&hellip;</p><img src="x.jpg"/>]]></description>
                  </item>
                </channel></rss>""");

        assertEquals(1, a.size());
        assertEquals("Florence Pugh’s ‘Avengers’ Stunt Double", a.get(0).title());
        assertEquals("Alan Cumming says he & Pugh&hellip;", a.get(0).summary()); // unknown entity left as-is
        assertEquals("https://example.com/story-1/", a.get(0).link());
        assertEquals("2026-09-30T18:05:12Z", a.get(0).publishedAt());
        assertEquals("example.com", a.get(0).source());
        assertEquals(Article.idFor("https://example.com/story-1/"), a.get(0).id());
    }

    @Test
    public void atomEntry() throws Exception {
        List<Article> a = parse("""
                <feed xmlns="http://www.w3.org/2005/Atom">
                  <entry>
                    <title>Atom headline</title>
                    <link rel="self" href="https://example.com/api/1"/>
                    <link rel="alternate" href="https://example.com/atom-1"/>
                    <updated>2026-09-30T10:00:00+02:00</updated>
                    <summary>Short summary</summary>
                  </entry>
                </feed>""");

        assertEquals(1, a.size());
        assertEquals("https://example.com/atom-1", a.get(0).link());
        assertEquals("2026-09-30T08:00:00Z", a.get(0).publishedAt());
        assertEquals("Short summary", a.get(0).summary());
    }

    @Test
    public void permalinkGuidStandsInForAMissingLink() throws Exception {
        List<Article> a = parse("""
                <rss><channel><item><title>T</title><guid>https://example.com/guid-1</guid></item>
                  <item><title>Not a permalink</title><guid isPermaLink="false">abc-123</guid></item>
                </channel></rss>""");

        assertEquals(1, a.size());
        assertEquals("https://example.com/guid-1", a.get(0).link());
    }

    @Test
    public void itemsWithoutTitleOrHttpLinkAreDropped() throws Exception {
        List<Article> a = parse("""
                <rss><channel>
                  <item><link>https://example.com/no-title</link></item>
                  <item><title>Relative link</title><link>/story</link></item>
                  <item><title>ok</title><link>https://example.com/ok</link></item>
                </channel></rss>""");

        assertEquals(List.of("ok"), a.stream().map(Article::title).toList());
    }

    @Test
    public void missingOrUnparseableDateFallsBackToFetchTime() throws Exception {
        List<Article> a = parse("""
                <rss><channel>
                  <item><title>No date</title><link>https://example.com/1</link></item>
                  <item><title>Bad date</title><link>https://example.com/2</link><pubDate>yesterday</pubDate></item>
                </channel></rss>""");

        assertTrue(a.stream().allMatch(x -> x.publishedAt().equals("2026-09-30T20:00:00Z")));
    }

    @Test
    public void rfc1123DateWithWrongOrMissingWeekdayStillParses() {
        // 30 September 2026 is a Wednesday.
        assertEquals(Instant.parse("2026-09-30T18:05:12Z"), FeedParser.rfc1123Instant("Tue, 30 Sep 2026 18:05:12 +0000"));
        assertEquals(Instant.parse("2026-09-30T18:05:12Z"), FeedParser.rfc1123Instant("30 Sep 2026 18:05:12 GMT"));
    }

    @Test
    public void summaryIsCapped() throws Exception {
        String longText = "word ".repeat(1000);
        List<Article> a = parse("<rss><channel><item><title>T</title><link>https://example.com/1</link>"
                + "<description>" + longText + "</description></item></channel></rss>");

        assertEquals(FeedParser.MAX_SUMMARY_LENGTH, a.get(0).summary().length());
    }

    @Test(expected = Exception.class)
    public void doctypeIsRejected() throws Exception {
        // XXE: an external entity would read a local file into the feed text.
        parse("""
                <?xml version="1.0"?>
                <!DOCTYPE rss [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <rss><channel><item><title>&xxe;</title><link>https://example.com/x</link></item></channel></rss>""");
    }
}
