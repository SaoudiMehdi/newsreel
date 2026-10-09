package readapi.domain.port;

import readapi.domain.model.Photo;
import readapi.domain.model.PhotoImage;

import java.net.URI;
import java.util.Optional;

/**
 * Wikimedia Commons, for actor photos (ADR-0065). Implemented by the HTTP adapter; an
 * in-memory fake in tests and the dev server.
 */
public interface PhotoSource {

    /** A usable file: its credit, and where its thumbnail is. */
    record Found(Photo credit, URI thumbnail) {}

    /**
     * @param commonsFile a file name as Wikidata gives it, e.g. "Anne Hathaway 2023.jpg"
     * @return empty if there's no such file, or it isn't an image with a stated licence
     * @throws UnavailableException if Commons can't be reached or read right now
     */
    Optional<Found> lookup(String commonsFile);

    /**
     * @param thumbnail a URI from {@link #lookup}
     * @throws UnavailableException if it can't be downloaded, or isn't an image of a usable size
     */
    PhotoImage download(URI thumbnail);

    /** Commons can't be reached, answered an error, or sent something unusable. */
    class UnavailableException extends RuntimeException {
        public UnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Too many requests to Commons are already running: try again shortly. */
    class BusyException extends UnavailableException {
        public BusyException(String message) {
            super(message, null);
        }
    }
}
