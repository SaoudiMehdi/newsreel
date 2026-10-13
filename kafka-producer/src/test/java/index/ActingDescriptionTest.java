package index;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** ADR-0074: real Wikidata descriptions from the index, kept or left out. */
public class ActingDescriptionTest {

    @Test
    public void actingAndCloseTradesAreKept() {
        for (String d : new String[]{
                "American actress (born 1982)",
                "American actor and film producer (born 1956)",
                "American rapper and actor",
                "Japanese voice actor",
                "American comedian and television host",
                "American filmmaker (born 1942)",
                "Canadian filmmaker and explorer",
                "French film director and screenwriter",
                "British television presenter",
        }) {
            assertTrue(d, ActingDescription.keeps(d));
        }
    }

    @Test
    public void peopleKnownForSomethingElseAreLeftOut() {
        for (String d : new String[]{
                "English playwright and poet (1564–1616)",
                "President of the United States (2017–2021; since 2025)",
                "Colombian singer-songwriter (born 1977)",
                "Brazilian footballer (1940–2022)",
                "Austrian alpine skier",
                "Spanish painter and sculptor (1881–1973)",
                "American media personality",  // "television personality" is kept; this isn't
        }) {
            assertFalse(d, ActingDescription.keeps(d));
        }
    }

    @Test
    public void noDescriptionIsKept() {
        assertTrue(ActingDescription.keeps(null));
    }

    @Test
    public void caseDoesNotMatterButWholeWordsDo() {
        assertTrue(ActingDescription.keeps("ACTRESS"));
        assertFalse(ActingDescription.keeps("reactor engineer"));
    }
}
