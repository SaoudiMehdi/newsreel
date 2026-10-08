package feed;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The most recently published article ids, bounded. A feed shows its latest ~10 items on
 * every poll; this stops the same items being republished every 15 minutes. It's only an
 * optimisation: after a restart the current items are published once more, and the
 * downstream upserts absorb the duplicates (ADR-0009). That holds for undated items too,
 * because NewsMatcher keeps the time an article was first stored under (ADR-0056).
 */
public final class SeenArticles {

    private final Map<String, Boolean> ids;

    public SeenArticles(int capacity) {
        this.ids = new LinkedHashMap<>(capacity, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > capacity;
            }
        };
    }

    /** @return true the first time an id is seen (so it should be published), false afterwards */
    public synchronized boolean markNew(String id) {
        return ids.put(id, Boolean.TRUE) == null;
    }
}
