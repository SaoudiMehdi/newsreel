package readapi.domain.port;

import readapi.domain.model.DeadLetter;

import java.util.List;

/**
 * Reads DeadLetterTopic (ADR-0044). Implemented by the Kafka adapter; an in-memory fake in
 * tests and the dev server. Read-only: replaying stays a command (DeadLetterReplayer).
 */
public interface DeadLetterReader {

    /**
     * @param retained how many dead letters the topic holds in all
     * @param newest   up to the requested number of the most recent ones, in any order
     */
    record Snapshot(long retained, List<DeadLetter> newest) {}

    /**
     * @param max most dead letters to return
     * @throws UnavailableException if the topic can't be read right now
     * @throws BusyException if too many reads are already running
     */
    Snapshot newest(int max);

    /** Kafka can't be reached or read in time. */
    class UnavailableException extends RuntimeException {
        public UnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Too many reads are already running (ADR-0059): try again shortly. */
    class BusyException extends UnavailableException {
        public BusyException(String message) {
            super(message, null);
        }
    }
}
