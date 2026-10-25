package matcher;

import org.junit.Test;

import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class NameIndexTest {

    private static NameIndex index(String... idNamePairs) {
        NameIndex index = new NameIndex();
        for (int i = 0; i < idNamePairs.length; i += 2) index.put(idNamePairs[i], idNamePairs[i + 1]);
        return index;
    }

    @Test
    public void matchesFullNamesInRealHeadlines() {
        // Headlines from the 2026-09-28 spike.
        NameIndex index = index("Q1", "Kristen Stewart", "Q2", "Riley Keough", "Q3", "Wagner Moura",
                "Q4", "Olivier Assayas");

        Set<String> found = index.match(
                "Kristen Stewart, Riley Keough and Wagner Moura to Star in Olivier Assayas’ Next Film ‘Spiritual World’");

        assertEquals(Set.of("Q1", "Q2", "Q3", "Q4"), found);
    }

    @Test
    public void aNameInsideALongerNameIsNotMatched() {
        // "Francis Ford" (a silent-era actor) inside "Francis Ford Coppola" (ADR-0084)
        NameIndex index = index("Q1", "Francis Ford", "Q2", "Francis Ford Coppola", "Q3", "Oscar Isaac");

        assertEquals(Set.of("Q2", "Q3"),
                index.match("Francis Ford Coppola Reunites With Oscar Isaac for Dracula"));
        assertEquals(Set.of("Q1"), index.match("A Francis Ford western, restored"));
    }

    @Test
    public void namesSideBySideAreBothMatched() {
        NameIndex index = index("Q1", "Emma Stone", "Q2", "Ryan Gosling");

        assertEquals(Set.of("Q1", "Q2"), index.match("Emma Stone Ryan Gosling reunion"));
    }

    @Test
    public void possessiveWithCurlyApostropheMatches() {
        NameIndex index = index("Q1", "Florence Pugh");

        assertEquals(Set.of("Q1"), index.match("Only Acted With Florence Pugh’s Stunt Double"));
    }

    @Test
    public void initialsMatchWithOrWithoutSpaces() {
        NameIndex index = index("Q1", "J. T. Walsh");

        assertEquals(Set.of("Q1"), index.match("A tribute to J.T. Walsh"));
        assertEquals(Set.of("Q1"), index.match("A tribute to J. T. Walsh"));
    }

    @Test
    public void apostrophesAndHyphensInsideNamesAreKept() {
        NameIndex index = index("Q1", "Lupita Nyong'o", "Q2", "Maria Canals-Barrera");

        assertEquals(Set.of("Q1", "Q2"), index.match("Lupita Nyong’o and Maria Canals-Barrera join the cast"));
    }

    @Test
    public void wholeWordsOnlyAndCaseSensitive() {
        NameIndex index = index("Q1", "Tom Hanks");

        assertTrue(index.match("Tom Hanksley opens a bakery").isEmpty());
        assertTrue(index.match("tom hanks in lower case").isEmpty());
        assertTrue(index.match("Tom and Hanks").isEmpty());
    }

    @Test
    public void singleWordNamesAreNotIndexed() {
        NameIndex index = new NameIndex();

        assertFalse(index.put("Q1", "Madonna"));
        assertTrue(index.match("New music from Madonna").isEmpty());
        assertEquals(0, index.size());
    }

    @Test
    public void renameRemovesTheOldName() {
        NameIndex index = index("Q1", "Old Name");
        index.put("Q1", "New Name");

        assertTrue(index.match("Old Name returns").isEmpty());
        assertEquals(Set.of("Q1"), index.match("New Name returns"));
        assertEquals(1, index.size());
    }

    @Test
    public void namesakesBothMatch() {
        NameIndex index = index("Q1", "Chris Evans", "Q2", "Chris Evans");

        assertEquals(Set.of("Q1", "Q2"), index.match("Chris Evans returns"));
    }

    @Test
    public void tokenizerTreatsNamesAndTextConsistently() {
        assertEquals(List.of("J", "T", "Walsh"), Tokens.ofName("J. T. Walsh"));
        assertEquals(List.of("Pugh"), Tokens.ofText("Pugh's"));
        assertEquals(List.of("Pugh's"), Tokens.ofName("Pugh's")); // names keep their own "'s"
    }
}
