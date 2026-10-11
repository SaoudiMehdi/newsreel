package readapi.domain.port;

import readapi.domain.model.Photo;
import readapi.domain.model.PhotoImage;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/** An in-memory {@link PhotoSource} for tests and the dev server; counts calls, and can simulate Commons being down or busy. */
public class InMemoryPhotoSource implements PhotoSource {

    /** A 1x1 transparent PNG. */
    public static final byte[] PNG = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=");

    public final Map<String, Photo> files = new java.util.concurrent.ConcurrentHashMap<>();
    public final List<String> lookups = new CopyOnWriteArrayList<>();
    public final List<URI> downloads = new CopyOnWriteArrayList<>();
    public volatile boolean unavailable;
    public volatile boolean busy;
    /** How long each lookup takes: a slow Commons. */
    public volatile long delayMillis;

    /** A file with a typical credit. */
    public InMemoryPhotoSource with(String file) {
        files.put(file, new Photo("Jane Photographer", "CC BY-SA 4.0", "https://creativecommons.org/licenses/by-sa/4.0",
                "https://commons.wikimedia.org/wiki/File:" + file.replace(' ', '_')));
        return this;
    }

    @Override
    public Optional<Found> lookup(String commonsFile) {
        lookups.add(commonsFile);
        if (delayMillis > 0) {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (busy) throw new BusyException("too many requests (simulated)");
        if (unavailable) throw new UnavailableException("Commons is down (simulated)", null);
        Photo credit = files.get(commonsFile);
        return credit == null ? Optional.empty()
                : Optional.of(new Found(credit, URI.create("https://upload.wikimedia.org/thumb/" + commonsFile.hashCode() + ".png")));
    }

    @Override
    public PhotoImage download(URI thumbnail) {
        downloads.add(thumbnail);
        if (busy) throw new BusyException("too many requests (simulated)");
        if (unavailable) throw new UnavailableException("Commons is down (simulated)", null);
        return new PhotoImage(PNG, "image/png");
    }
}
