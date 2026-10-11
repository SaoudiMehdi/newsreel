package readapi.domain.service;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * A cache whose values expire, rebuilt by one caller at a time (ADR-0067). While one caller
 * rebuilds an expired value, the others get the previous one; only the very first build makes
 * them wait. If a rebuild fails, the previous value keeps being served until the next try.
 */
final class SingleFlightCache<K, V> {

    private record Entry<V>(Instant at, V value) {}

    private final Duration ttl;
    private final Map<K, Entry<V>> values = new ConcurrentHashMap<>();
    private final Map<K, CompletableFuture<V>> building = new ConcurrentHashMap<>();

    SingleFlightCache(Duration ttl) {
        this.ttl = ttl;
    }

    V get(K key, Instant now, Supplier<V> build) {
        Entry<V> current = values.get(key);
        if (current != null && current.at().plus(ttl).isAfter(now)) return current.value();
        CompletableFuture<V> mine = new CompletableFuture<>();
        CompletableFuture<V> other = building.putIfAbsent(key, mine);
        if (other != null) {
            if (current != null) return current.value();   // someone is rebuilding: the previous value
            try {
                return other.join();                        // the first build: wait for it
            } catch (CompletionException e) {
                if (e.getCause() instanceof RuntimeException r) throw r;
                if (e.getCause() instanceof Error err) throw err;
                throw e;
            }
        }
        try {
            V value = build.get();
            values.put(key, new Entry<>(now, value));
            mine.complete(value);
            return value;
        } catch (Throwable t) {
            // Anything, an Error too (ADR-0069): whoever waits on this build must be released.
            mine.completeExceptionally(t);
            if (t instanceof RuntimeException && current != null) return current.value();
            throw t;
        } finally {
            building.remove(key, mine);
        }
    }
}
