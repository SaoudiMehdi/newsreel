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
    void aSlowLookupDoesNotHoldTheProfile() throws Exception {
        // ADR-0067: the profile waits CREDIT_WAIT at most; the lookup carries on and is cached.
        commons.delayMillis = PhotoService.CREDIT_WAIT.toMillis() + 1000;
        long start = System.nanoTime();
        assertEquals(Optional.empty(), photos.credit(anne), "answered without the photo");
        long millis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(millis < PhotoService.CREDIT_WAIT.toMillis() + 500, "waited " + millis + " ms");

        Thread.sleep(1500);   // the lookup finishes in the background
        commons.delayMillis = 0;
        assertTrue(photos.credit(anne).isPresent(), "the next view has it");
        assertEquals(1, commons.lookups.size(), "looked up once");
    }

    @Test
    void concurrentRequestsShareOneLookup() throws Exception {
        commons.delayMillis = 300;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(10);
        java.util.List<java.util.concurrent.Future<Optional<Photo>>> views = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) views.add(pool.submit(() -> photos.credit(anne)));
        for (var view : views) assertTrue(view.get().isPresent());
        pool.shutdown();
        assertEquals(1, commons.lookups.size(), "ten views, one lookup");
    }

    @Test
    void theThumbnailCacheIsBoundedByBytes() {
        PhotoService.Lru<String, byte[]> lru = new PhotoService.Lru<>(100, 10, b -> b.length);
        Instant later = clock.now.plusSeconds(60);
        lru.put("a", new byte[4], later);
        lru.put("b", new byte[4], later);
        lru.get("a", clock.now);              // a is now the most recently used
        lru.put("c", new byte[4], later);     // 12 bytes > 10: the least recently used (b) goes
        assertEquals(null, lru.get("b", clock.now));
        assertTrue(lru.get("a", clock.now) != null && lru.get("c", clock.now) != null);
        assertEquals(8, lru.weight());
        lru.put("huge", new byte[11], later); // larger than the whole cache: not kept
        assertEquals(null, lru.get("huge", clock.now));
        assertEquals(2, lru.size());

        PhotoService.Lru<String, byte[]> counted = new PhotoService.Lru<>(2, Long.MAX_VALUE, b -> 0);
        counted.put("x", new byte[0], later);
        counted.put("y", new byte[0], later);
        counted.put("z", new byte[0], later);
        assertEquals(2, counted.size(), "and by count");
    }

    @Test
    void aBusyLookupLeavesTheProfileWithoutAPhotoInsteadOfFailing() {
        // ADR-0069: credit() never throws, busy included (a regression in ADR-0067).
        commons.busy = true;
        assertEquals(Optional.empty(), photos.credit(anne));
        commons.busy = false;
        assertTrue(photos.credit(anne).isPresent(), "busy isn't remembered");
    }

    @Test
    void busyIsNotRememberedAsAFailure() {
        commons.busy = true;
        assertThrows(PhotoSource.BusyException.class, () -> photos.image(anne.id()));
        commons.busy = false;
        assertTrue(photos.image(anne.id()).isPresent(), "the next request tries again");
    }
}
