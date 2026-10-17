package feed;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class RobotsTxtTest {

    private static RobotsTxt rules(String text) {
        return RobotsTxt.parse(text, "Newsreel");
    }

    @Test
    public void theCrawlersOwnGroupWinsOverTheStarGroup() {
        RobotsTxt r = rules("""
                User-agent: *
                Disallow: /

                User-agent: newsreel
                Disallow: /private
                """);

        assertTrue("the star group's Disallow: / doesn't apply", r.allows("/rss/news.xml"));
        assertFalse(r.allows("/private"));
    }

    @Test
    public void theStarGroupAppliesWhenNoneNamesTheCrawler() {
        RobotsTxt r = rules("""
                User-agent: GPTBot
                Disallow: /

                User-agent: *
                Disallow: /search
                """);

        assertTrue(r.allows("/feed.xml"));
        assertFalse(r.allows("/search?q=x"));
    }

    @Test
    public void consecutiveUserAgentLinesShareAGroup() {
        RobotsTxt r = rules("""
                User-agent: Googlebot
                User-agent: Newsreel
                Disallow: /feeds/
                """);

        assertFalse(r.allows("/feeds/all.rss"));
    }

    @Test
    public void theLongestRuleWinsAndAllowWinsATie() {
        RobotsTxt r = rules("""
                User-agent: *
                Disallow: /news
                Allow: /news/rss
                Disallow: /same
                Allow: /same
                """);

        assertFalse(r.allows("/news/today"));
        assertTrue(r.allows("/news/rss.xml"));
        assertTrue(r.allows("/same"));
    }

    @Test
    public void wildcardsAndEndAnchorsMatch() {
        RobotsTxt r = rules("""
                User-agent: *
                Disallow: /*.php$
                Disallow: /*?print=
                """);

        assertFalse(r.allows("/index.php"));
        assertTrue(r.allows("/index.php?x=1"));
        assertFalse(r.allows("/story?print=1"));
        assertTrue(r.allows("/feed.xml"));
    }

    @Test
    public void anEmptyDisallowOrNoGroupAllowsEverything() {
        assertTrue(rules("User-agent: *\nDisallow:\n").allows("/anything"));
        assertTrue(rules("# nothing here\nSitemap: https://x/sitemap.xml\n").allows("/anything"));
        assertTrue(RobotsTxt.ALLOW_ALL.allows("/anything"));
    }

    @Test
    public void commentsAndCaseAreIgnored() {
        RobotsTxt r = rules("USER-AGENT: NEWSREEL # us\nDISALLOW: /x # not this\n");

        assertFalse(r.allows("/x/y"));
    }
}
