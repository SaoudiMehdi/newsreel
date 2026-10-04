package readapi.domain.service;

import readapi.domain.model.DeadLetter;
import readapi.domain.model.DeadLetterPage;
import readapi.domain.port.DeadLetterReader;

import java.util.Comparator;
import java.util.List;

/** The newest dead letters, optionally from one source topic (ADR-0044). Plain Java. */
public class DeadLetterService {

    /** Dead letters read when filtering by source topic, since the filter is applied after reading. */
    static final int FILTER_WINDOW = 500;

    private final DeadLetterReader reader;

    public DeadLetterService(DeadLetterReader reader) {
        this.reader = reader;
    }

    /**
     * @param originalTopic only dead letters from this topic, or null for all
     * @param limit         most dead letters returned
     */
    public DeadLetterPage newest(String originalTopic, int limit) {
        DeadLetterReader.Snapshot snapshot = reader.newest(originalTopic == null ? limit : FILTER_WINDOW);
        List<DeadLetter> letters = snapshot.newest().stream()
                .filter(d -> originalTopic == null || originalTopic.equals(d.originalTopic()))
                .sorted(Comparator.comparing(DeadLetter::failedAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(limit)
                .toList();
        return new DeadLetterPage(snapshot.retained(), letters);
    }
}
