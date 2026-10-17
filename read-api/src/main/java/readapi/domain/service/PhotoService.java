package readapi.domain.service;

import readapi.domain.model.Actor;
import readapi.domain.model.Photo;
import readapi.domain.model.PhotoImage;
import readapi.domain.port.ActorReadStore;
import readapi.domain.port.PhotoSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.ToLongFunction;

/**
 * Actor photos from Wikimedia Commons, served by Newsreel with their credit (ADR-0065).
 * Visitors never contact Wikimedia: the read API looks the file up, downloads its thumbnail,
 * and keeps both in bounded caches, so Commons sees one request per photo a day at most.
 *
 * <p>ADR-0067: a file is looked up once however many requests want it at the same time, in
 * the background; a profile waits for it only briefly, and the thumbnails' cache is bounded
 * by bytes as well as by count.
 */
public class PhotoService {

    /** How long a lookup (found or not) and a thumbnail are kept. Photos rarely change. */
    static final Duration KEEP = Duration.ofHours(24);
    /** How long a failed lookup is remembered, so a Commons outage isn't hammered. */
    static final Duration KEEP_FAILURE = Duration.ofMinutes(5);
    /** How long a profile waits for an uncached lookup before answering without a photo. */
    static final Duration CREDIT_WAIT = Duration.ofMillis(1500);
    /** How long a photo request waits for its lookup: beyond the adapter's own limits. */
    static final Duration IMAGE_WAIT = Duration.ofSeconds(30);
    /** Lookups kept: small records, the actors people actually open. */
    static final int MAX_LOOKUPS = 5_000;
    /** Thumbnails kept: at most this many, and at most {@link #MAX_IMAGE_BYTES} in all. */
    static final int MAX_IMAGES = 300;
    static final long MAX_IMAGE_BYTES = 32L * 1024 * 1024;

    private final ActorReadStore store;
    private final PhotoSource source;
    private final Clock clock;
    private final Executor background;

    /** A lookup's outcome: the file (or empty: none usable), or a failure, remembered briefly. */
    private record Lookup(Optional<PhotoSource.Found> found, boolean failed) {}

    private final Lru<String, Lookup> lookups = new Lru<>(MAX_LOOKUPS, Long.MAX_VALUE, l -> 0);
    private final Lru<String, PhotoImage> images = new Lru<>(MAX_IMAGES, MAX_IMAGE_BYTES, i -> i.bytes().length);
    /** Lookups running now, one per file. */
    private final Map<String, CompletableFuture<Lookup>> running = new ConcurrentHashMap<>();

    public PhotoService(ActorReadStore store, PhotoSource source, Clock clock) {
        this(store, source, clock, task -> Thread.ofVirtual().name("photo-lookup").start(task));
    }

    PhotoService(ActorReadStore store, PhotoSource source, Clock clock, Executor background) {
        this.store = store;
        this.source = source;
        this.clock = clock;
        this.background = background;
    }

    /**
     * The credit for this actor's photo; empty if their photo or its licence is unknown, if
     * Commons can't be reached, or if the lookup takes longer than {@link #CREDIT_WAIT} (it
     * carries on, and a later view has the photo). Never throws: a profile must not fail
     * because of its photo (ADR-0069).
     */
    public Optional<Photo> credit(Actor actor) {
        if (actor.image() == null) return Optional.empty();
        try {
            Lookup lookup = await(lookup(actor.image()), CREDIT_WAIT);
            return lookup == null || lookup.failed() ? Optional.empty() : lookup.found().map(PhotoSource.Found::credit);
        } catch (PhotoSource.UnavailableException e) {   // busy too: no photo this time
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
        Lookup lookup = await(lookup(file), IMAGE_WAIT);
        if (lookup == null) throw new PhotoSource.UnavailableException("Commons is taking too long", null);
        if (lookup.failed()) throw new PhotoSource.UnavailableException("Commons was unavailable moments ago", null);
        if (lookup.found().isEmpty()) return Optional.empty();
        String key = lookup.found().get().thumbnail().toString();
        PhotoImage cached = images.get(key, now());
        if (cached != null) return Optional.of(cached);
        PhotoImage image = source.download(lookup.found().get().thumbnail());
        images.put(key, image, now().plus(KEEP));
        return Optional.of(image);
    }

    /** The cached lookup, or the one running for this file, or a new one in the background. */
    private CompletableFuture<Lookup> lookup(String file) {
        Lookup cached = lookups.get(file, now());
        if (cached != null) return CompletableFuture.completedFuture(cached);
        CompletableFuture<Lookup> mine = new CompletableFuture<>();
        CompletableFuture<Lookup> other = running.putIfAbsent(file, mine);
        if (other != null) return other;
        background.execute(() -> {
            // Out of "running" before completing: a caller woken by the outcome (a busy Commons,
            // say) who asks again must start a new lookup, not get this finished one back
            Lookup outcome;
            try {
                outcome = lookupNow(file);
            } catch (Throwable e) {
                running.remove(file, mine);
                mine.completeExceptionally(e);
                return;
            }
            running.remove(file, mine);
            mine.complete(outcome);
        });
        return mine;
    }

    private Lookup lookupNow(String file) {
        try {
            Lookup found = new Lookup(source.lookup(file), false);
            lookups.put(file, found, now().plus(KEEP));
            return found;
        } catch (PhotoSource.BusyException e) {
            throw e;   // not Commons' fault: nothing to remember
        } catch (PhotoSource.UnavailableException e) {
            Lookup failed = new Lookup(Optional.empty(), true);
            lookups.put(file, failed, now().plus(KEEP_FAILURE));
            return failed;
        }
    }

    /** The lookup's outcome, or null if it isn't done within {@code wait}. */
    private static Lookup await(CompletableFuture<Lookup> lookup, Duration wait) {
        try {
            return lookup.get(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return null;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof PhotoSource.UnavailableException u) throw u;   // busy
            throw new PhotoSource.UnavailableException("Lookup failed: " + e.getCause(), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private Instant now() {
        return Instant.now(clock);
    }

    /** A least-recently-used map whose entries expire, bounded by count and by total weight. */
    static final class Lru<K, V> {
        private record Entry<V>(V value, Instant expires, long weight) {}

        private final Map<K, Entry<V>> map = new LinkedHashMap<>(16, 0.75f, true);
        private final int maxEntries;
        private final long maxWeight;
        private final ToLongFunction<V> weigher;
        private long weight;

        Lru(int maxEntries, long maxWeight, ToLongFunction<V> weigher) {
            this.maxEntries = maxEntries;
            this.maxWeight = maxWeight;
            this.weigher = weigher;
        }

        synchronized V get(K key, Instant now) {
            Entry<V> e = map.get(key);
            if (e == null) return null;
            if (!e.expires().isAfter(now)) {
                remove(key);
                return null;
            }
            return e.value();
        }

        synchronized void put(K key, V value, Instant expires) {
            long w = weigher.applyAsLong(value);
            if (w > maxWeight) return;   // would evict everything else: not kept
            remove(key);
            map.put(key, new Entry<>(value, expires, w));
            weight += w;
            Iterator<Map.Entry<K, Entry<V>>> eldest = map.entrySet().iterator();
            while ((map.size() > maxEntries || weight > maxWeight) && eldest.hasNext()) {
                weight -= eldest.next().getValue().weight();
                eldest.remove();
            }
        }

        synchronized int size() {
            return map.size();
        }

        synchronized long weight() {
            return weight;
        }

        private void remove(K key) {
            Entry<V> old = map.remove(key);
            if (old != null) weight -= old.weight();
        }
    }
}
