package readapi.web.dto;

import org.junit.jupiter.api.Test;
import readapi.domain.model.Actor;
import readapi.domain.model.FeedItem;
import readapi.domain.model.FeedPage;
import readapi.domain.model.Role;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-0081: a sensitive story is flagged, and comes without a face. */
class ResponsesTest {

    private static final Instant T = Instant.parse("2026-10-24T08:00:00Z");
    private static final Actor ANNE =
            new Actor("Q1", "Anne Example", LocalDate.of(1982, 11, 12), null, 50, null, null, "Actor", "Anne.jpg");

    private static Responses.FeedEntry entry(String title) {
        FeedItem item = new FeedItem("n", T, title, "https://x/n", "collider.com",
                List.of(new FeedItem.ActorRef("Q1", Role.SUBJECT)));
        return Responses.FeedResponse.of(new FeedPage(List.of(item), null), id -> ANNE).news().get(0);
    }

    @Test
    void aSensitiveStoryComesWithoutPhotos() {
        Responses.FeedEntry e = entry("Anne Example arrested in Los Angeles");
        assertTrue(e.sensitive());
        assertNull(e.actors().get(0).photo());
        assertEquals("Anne Example", e.actors().get(0).name(), "still named and linked");
    }

    @Test
    void anOrdinaryStoryKeepsItsPhoto() {
        Responses.FeedEntry e = entry("Anne Example joins a new series");
        assertFalse(e.sensitive());
        assertEquals("/api/actors/Q1/photo", e.actors().get(0).photo());
    }
}
