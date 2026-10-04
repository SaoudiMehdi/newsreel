package readapi.domain.port;

import readapi.domain.model.DeadLetter;

import java.util.ArrayList;
import java.util.List;

/** An in-memory {@link DeadLetterReader} for tests and the dev server; can simulate Kafka being down. */
public class InMemoryDeadLetterReader implements DeadLetterReader {

    public final List<DeadLetter> letters = new ArrayList<>();
    public boolean unavailable;
    public int lastMax;

    @Override
    public Snapshot newest(int max) {
        lastMax = max;
        if (unavailable) throw new UnavailableException("Kafka is down (simulated)", null);
        List<DeadLetter> newest = letters.subList(Math.max(0, letters.size() - max), letters.size());
        return new Snapshot(letters.size(), List.copyOf(newest));
    }
}
