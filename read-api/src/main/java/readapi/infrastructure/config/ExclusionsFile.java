package readapi.infrastructure.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import readapi.domain.model.Exclusions;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * The operator's exclusions file (ADR-0075), {@code exclusions.file} (EXCLUSIONS_FILE), read
 * again when it changes: checked at most every {@value #CHECK_SECONDS} s, so an edit takes
 * effect within that, with no restart. No file, or no setting, means nothing is excluded. A
 * file that can't be read keeps the last good list, and says so in the log.
 */
class ExclusionsFile implements Supplier<Exclusions> {

    static final int CHECK_SECONDS = 30;

    private static final Logger log = LoggerFactory.getLogger(ExclusionsFile.class);

    private final Path path;
    private final Clock clock;
    private volatile Exclusions current = Exclusions.NONE;
    private volatile Instant modified;
    private volatile Instant checked = Instant.EPOCH;

    ExclusionsFile(String file) {
        // The system clock, not the domain's bean: only for when to look at the file again
        this(file, Clock.systemUTC());
    }

    ExclusionsFile(String file, Clock clock) {
        this.path = file.isBlank() ? null : Path.of(file);
        this.clock = clock;
    }

    @Override
    public Exclusions get() {
        if (path == null) return Exclusions.NONE;
        Instant now = clock.instant();
        if (Duration.between(checked, now).getSeconds() >= CHECK_SECONDS) {
            checked = now;
            reloadIfChanged();
        }
        return current;
    }

    /**
     * The file's lines as UTF-8, or as Windows-1252 when it was saved in that encoding: an
     * objection must never be held back because of how the file was saved.
     */
    static java.util.List<String> readLines(Path path) throws IOException {
        try {
            return Files.readAllLines(path, StandardCharsets.UTF_8);
        } catch (MalformedInputException e) {
            log.warn("Exclusions file {} isn't UTF-8: read as Windows-1252; save it as UTF-8", path);
            return Files.readAllLines(path, Charset.forName("windows-1252"));
        }
    }

    private synchronized void reloadIfChanged() {
        try {
            if (!Files.exists(path)) {
                if (modified != null) log.warn("Exclusions file {} is gone: keeping the last list", path);
                return;
            }
            Instant m = Files.getLastModifiedTime(path).toInstant();
            if (m.equals(modified)) return;
            Exclusions read = Exclusions.parse(readLines(path));
            if (!read.malformed().isEmpty()) {
                log.error("Exclusions file {}: ignored malformed lines {}", path, read.malformed());
            }
            current = read;
            modified = m;
            log.info("Exclusions loaded from {}: {} actors, {} articles, {} links, {} photos, {} sources", path,
                    read.actors().size(), read.articles().size(), read.links().size(), read.photos().size(),
                    read.sources().size());
        } catch (IOException e) {
            log.error("Exclusions file {} can't be read, keeping the last list: {}", path, e.toString());
        }
    }
}
