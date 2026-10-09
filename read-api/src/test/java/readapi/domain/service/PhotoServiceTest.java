package readapi.domain.service;

import org.junit.jupiter.api.Test;
import readapi.domain.model.Actor;
import readapi.domain.model.Photo;
import readapi.domain.port.InMemoryActorReadStore;
import readapi.domain.port.InMemoryPhotoSource;
import readapi.domain.port.PhotoSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-0065: photos looked up and downloaded once, cached, and never breaking a profile. */
class PhotoServiceTest {

    private static final String FILE = "Anne Hathaway 2023.jpg";

    /** A clock the test moves forward. */
    private static final class MovingClock extends Clock {
        Instant now = Instant.parse("2026-10-09T12:00:00Z");

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private final InMemoryActorReadStore store = new InMemoryActorReadStore();
    private final InMemoryPhotoSource commons = new InMemoryPhotoSource().with(FILE);
    private final MovingClock clock = new MovingClock();
    private final PhotoService photos = new PhotoService(store, commons, clock);
    private final Actor anne = actor("Q36301", FILE);

    PhotoServiceTest() {
        store.actors.put(anne.id(), anne);
        store.actors.put("Q2", actor("Q2", null));
        store.actors.put("Q3", actor("Q3", "Not on Commons.jpg"));
    }

    private static Actor actor(String id, String image) {
        return new Actor(id, "Name " + id, null, null, 10, null, null, null, image);
    }

    @Test
    void theCreditComesFromCommons() {
        Photo credit = photos.credit(anne).orElseThrow();
        assertEquals("CC BY-SA 4.0", credit.licence());
        assertEquals("Jane Photographer", credit.author());
    }

    @Test
    void noPhotoWithoutAFileOrAUsableOne() {
        assertEquals(Optional.empty(), photos.credit(actor("Q2", null)));
        assertEquals(Optional.empty(), photos.image("Q2"));
        assertEquals(Optional.empty(), photos.credit(actor("Q3", "Not on Commons.jpg")));
        assertEquals(Optional.empty(), photos.image("Q3"));
        assertEquals(Optional.empty(), photos.image("Q404"), "an unknown actor");
        assertEquals(1, commons.lookups.size(), "no file, no lookup; a missing file is looked up once");
    }

    @Test
    void lookupsAndThumbnailsAreCachedForADay() {
        photos.credit(anne);
        assertArrayEquals(InMemoryPhotoSource.PNG, photos.image(anne.id()).orElseThrow().bytes());
        photos.image(anne.id());
        photos.credit(anne);
        assertEquals(1, commons.lookups.size());
        assertEquals(1, commons.downloads.size());

        clock.now = clock.now.plus(PhotoService.KEEP);
        photos.image(anne.id());
        assertEquals(2, commons.lookups.size(), "a day later, looked up again");
        assertEquals(2, commons.downloads.size());
    }

    @Test
    void aCommonsOutageHidesThePhotoButNotTheProfile() {
        commons.unavailable = true;
        assertEquals(Optional.empty(), photos.credit(anne), "the profile shows no photo");
        assertThrows(PhotoSource.UnavailableException.class, () -> photos.image(anne.id()),
                "the photo itself answers \"unavailable\" (503), not \"none\" (404)");
        assertEquals(1, commons.lookups.size(), "not retried while remembered");

        commons.unavailable = false;
        clock.now = clock.now.plus(PhotoService.KEEP_FAILURE);
        assertTrue(photos.credit(anne).isPresent(), "retried after a few minutes");
    }

    @Test
    void busyIsNotRememberedAsAFailure() {
        commons.busy = true;
        assertThrows(PhotoSource.BusyException.class, () -> photos.image(anne.id()));
        commons.busy = false;
        assertTrue(photos.image(anne.id()).isPresent(), "the next request tries again");
    }
}
