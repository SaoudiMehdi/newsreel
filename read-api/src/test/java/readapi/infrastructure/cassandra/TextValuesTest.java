package readapi.infrastructure.cassandra;

import org.junit.jupiter.api.Test;
import readapi.domain.model.FeedItem;
import readapi.domain.model.Role;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Stored text to typed values: anything that doesn't parse becomes null. */
class TextValuesTest {

    @Test
    void dates() {
        assertEquals(LocalDate.of(1982, 11, 12), TextValues.date("1982-11-12"));
        assertEquals(LocalDate.of(1982, 11, 12), TextValues.date("1982-11-12T00:00:00Z"));
        assertNull(TextValues.date("1982"));
        assertNull(TextValues.date("1982-02-30"));
        assertNull(TextValues.date(null));
    }

    @Test
    void integers() {
        assertEquals(7, TextValues.integer(" 7 "));
        assertNull(TextValues.integer("seven"));
        assertNull(TextValues.integer(null));
    }

    @Test
    void instantsRoundTripTheStoredForm() {
        Instant i = TextValues.instant("2026-10-04T08:00:00Z");
        assertEquals(Instant.parse("2026-10-04T08:00:00Z"), i);
        assertEquals("2026-10-04T08:00:00Z", TextValues.text(i), "the paging bound must match NewsMatcher's text");
        assertNull(TextValues.instant("yesterday"));
    }

    @Test
    void roles() {
        assertEquals(Role.SUBJECT, TextValues.role("subject"));
        assertEquals(Role.MENTIONED, TextValues.role("mentioned"));
        assertNull(TextValues.role(null), "rows written before ADR-0039");
        assertNull(TextValues.role("star"));
    }

    @Test
    void actorRefsKeepOrderAndSkipWhatDoesntParse() {
        assertEquals(List.of(new FeedItem.ActorRef("Q1", Role.SUBJECT), new FeedItem.ActorRef("Q22", Role.MENTIONED)),
                TextValues.actorRefs(" Q1:subject  bad Q3:star nm9:subject Q22:mentioned "));
        assertEquals(List.of(), TextValues.actorRefs(null));
        assertEquals(List.of(), TextValues.actorRefs(""));
    }
}
