package readapi.domain.service;

import readapi.domain.model.Actor;
import readapi.domain.model.Photo;
import readapi.domain.model.PhotoImage;
import readapi.domain.port.ActorReadStore;
import readapi.domain.port.PhotoSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Actor photos from Wikimedia Commons, served by Newsreel with their credit (ADR-0065).
 * Visitors never contact Wikimedia: the read API looks the file up, downloads its thumbnail,
 * and keeps both in bounded caches, so Commons sees one request per photo a day at most.
 */
public class PhotoService {

    /** How long a lookup (found or not) and a thumbnail are kept. Photos rarely change. */
    static final Duration KEEP = Duration.ofHours(24);
    /** How long a failed lookup is remembered, so a Commons outage isn't hammered. */
    static final Duration KEEP_FAILURE = Duration.ofMinutes(5);
    /** Lookups kept: small records, the actors people actually open. */
    static final int MAX_LOOKUPS = 5_000;
    /** Thumbnails kept: about 50 KB each, so about 15 MB. */
    static final int MAX_IMAGES = 300;

    private final ActorReadStore store;
    private final PhotoSource source;
    private final Clock clock;
    /** A lookup's outcome: the file (or empty: none usable), or a failure, remembered briefly. */
    private record Lookup(Optional<PhotoSource.Found> found, boolean failed) {}

    private final Lru<String, Lookup> lookups = new Lru<>(MAX_LOOKUPS);
    private final Lru<String, PhotoImage> images = new Lru<>(MAX_IMAGES);

    public PhotoService(ActorReadStore store, PhotoSource source, Clock clock) {
        this.store = store;
        this.source = source;
        this.clock = clock;
    }

    /**
     * The credit for this actor's photo; empty if their photo or its licence is unknown, or if
     * Commons can't be reached (the profile then shows no photo).
     */
    public Optional<Photo> credit(Actor actor) {
        if (actor.image() == null) return Optional.empty();
        try {
            return found(actor.image()).map(PhotoSource.Found::credit);
        } catch (PhotoSource.UnavailableException e) {
            return Optional.empty();
        }
    }

    /**
     * This actor's photo; empty if there's none to show.
     *
     * @throws PhotoSource.UnavailableException if Commons can't be reached right now
     */
    public Optional<PhotoImage> image(String actorId) {
        String file = store.findActor(actorId).map(Actor::image).orElse(null);
        if (file == null) return Optional.empty();
        Optional<PhotoSource.Found> found = found(file);
        if (found.isEmpty()) return Optional.empty();
        String key = found.get().thumbnail().toString();
        PhotoImage cached = images.get(key, now());
        if (cached != null) return Optional.of(cached);
        PhotoImage image = source.download(found.get().thumbnail());
        images.put(key, image, now().plus(KEEP));
        return Optional.of(image);
    }

    private Optional<PhotoSource.Found> found(String file) {
        Lookup cached = lookups.get(file, now());
        if (cached != null) {
            if (cached.failed()) throw new PhotoSource.UnavailableException("Commons was unavailable moments ago", null);
            return cached.found();
        }
        try {
            Optional<PhotoSource.Found> found = source.lookup(file);
            lookups.put(file, new Lookup(found, false), now().plus(KEEP));
            return found;
        } catch (PhotoSource.BusyException e) {
            throw e;   // not Commons' fault: nothing to remember
        } catch (PhotoSource.UnavailableException e) {
            lookups.put(file, new Lookup(Optional.empty(), true), now().plus(KEEP_FAILURE));
            throw e;
        }
    }

    private Instant now() {
        return Instant.now(clock);
    }

    /** A least-recently-used map whose entries also expire. */
    private static final class Lru<K, V> {
        private record Entry<V>(V value, Instant expires) {}

        private final Map<K, Entry<V>> map;

        Lru(int max) {
            this.map = new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<K, Entry<V>> eldest) {
                    return size() > max;
                }
            };
        }

        synchronized V get(K key, Instant now) {
            Entry<V> e = map.get(key);
            if (e == null) return null;
            if (!e.expires().isAfter(now)) {
                map.remove(key);
                return null;
            }
            return e.value();
        }

        synchronized void put(K key, V value, Instant expires) {
            map.put(key, new Entry<>(value, expires));
        }
    }
}
