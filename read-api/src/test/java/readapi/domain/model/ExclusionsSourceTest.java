package readapi.domain.model;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-0081 and ADR-0083: a publisher who opted out, named as its stories show it. */
class ExclusionsSourceTest {

    @Test
    void aSourceIsAHostOrTheCreditAPublisherAsksFor() {
        Exclusions e = Exclusions.parse(List.of("source variety.com", "source bbc.co.uk/news"));
        assertTrue(e.hidesSource("variety.com"));
        assertTrue(e.hidesSource("bbc.co.uk/news"));
        assertFalse(e.hidesSource("bbc.co.uk"), "only the name stories are shown under");
        assertEquals(List.of(), e.malformed());
    }

    @Test
    void aSourceThatIsntAHostIsMalformed() {
        Exclusions e = Exclusions.parse(List.of("source variety", "source /news", "source bbc.co.uk/"));
        assertEquals(3, e.malformed().size());
    }
}
