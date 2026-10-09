import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** ADR-0061: the summary shortened for the list tables, so feed cards need no second read. */
public class NewsMatcherStandfirstTest {

    @Test
    public void aShortSummaryIsKeptWhole() {
        assertEquals("A new trailer was released.", NewsMatcher.standfirst("  A new trailer was released. "));
    }

    @Test
    public void aLongOneIsCutAtTheLastWordThatFits() {
        String summary = "word ".repeat(100).strip();   // 499 characters
        String s = NewsMatcher.standfirst(summary);
        assertTrue(s.length() + " characters", s.length() <= NewsMatcher.MAX_STANDFIRST);
        assertTrue(s.endsWith("word…"));
        assertTrue("no half word", summary.startsWith(s.substring(0, s.length() - 1)));
    }

    @Test
    public void oneVeryLongWordIsCutInside() {
        String s = NewsMatcher.standfirst("x".repeat(500));
        assertEquals(NewsMatcher.MAX_STANDFIRST, s.length());
        assertTrue(s.endsWith("…"));
    }

    @Test
    public void noSummaryGivesNone() {
        assertNull(NewsMatcher.standfirst(null));
        assertNull(NewsMatcher.standfirst("   "));
    }
}
