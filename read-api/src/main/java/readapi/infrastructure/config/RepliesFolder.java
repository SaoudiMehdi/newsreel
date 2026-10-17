package readapi.infrastructure.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import readapi.domain.model.Reply;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The operator's replies folder (ADR-0077), {@code replies.dir} (REPLIES_DIR): one file per
 * person, named by their Wikidata id ({@code Q36301.txt}), shown on their profile. Read again
 * when a file is added, changed or removed, checked at most every {@value #CHECK_SECONDS} s,
 * so publishing a reply needs no code change and no restart. No folder, or no setting, means
 * no replies. A folder that can't be read keeps the last replies, and says so in the log.
 */
class RepliesFolder implements Function<String, Optional<Reply>> {

    static final int CHECK_SECONDS = 30;
    private static final Pattern FILE = Pattern.compile("(Q\\d{1,12})\\.txt");

    private static final Logger log = LoggerFactory.getLogger(RepliesFolder.class);

    private final Path dir;
    private final Clock clock;
    private volatile Map<String, Reply> current = Map.of();
    private volatile Map<String, Instant> modified = Map.of();
    private volatile Instant checked = Instant.EPOCH;

    RepliesFolder(String dir) {
        this(dir, Clock.systemUTC());
    }

    RepliesFolder(String dir, Clock clock) {
        this.dir = dir.isBlank() ? null : Path.of(dir);
        this.clock = clock;
    }

    @Override
    public Optional<Reply> apply(String actorId) {
        if (dir == null) return Optional.empty();
        Instant now = clock.instant();
        if (Duration.between(checked, now).getSeconds() >= CHECK_SECONDS) {
            checked = now;
            reloadIfChanged();
        }
        return Optional.ofNullable(current.get(actorId));
    }

    private synchronized void reloadIfChanged() {
        if (!Files.isDirectory(dir)) {
            if (!current.isEmpty()) log.warn("Replies folder {} is gone: keeping the last replies", dir);
            return;
        }
        try {
            Map<String, Instant> seen = new HashMap<>();
            try (Stream<Path> files = Files.list(dir)) {
                for (Path file : (Iterable<Path>) files::iterator) {
                    var m = FILE.matcher(file.getFileName().toString());
                    if (m.matches() && Files.isRegularFile(file)) {
                        seen.put(m.group(1), Files.getLastModifiedTime(file).toInstant());
                    }
                }
            }
            if (seen.equals(modified)) return;
            Map<String, Reply> read = new HashMap<>();
            for (Map.Entry<String, Instant> file : seen.entrySet()) {
                Path path = dir.resolve(file.getKey() + ".txt");
                List<String> lines;
                try {
                    lines = Files.readAllLines(path, StandardCharsets.UTF_8);
                } catch (MalformedInputException e) {
                    // One file saved in another encoding mustn't hold back every other reply:
                    // read it as Windows-1252, the usual culprit, and say so
                    log.warn("Reply {} isn't UTF-8: read as Windows-1252; save it as UTF-8", path);
                    lines = Files.readAllLines(path, Charset.forName("windows-1252"));
                } catch (IOException e) {
                    log.error("Reply {} can't be read, left out: {}", path, e.toString());
                    continue;
                }
                Reply reply = Reply.parse(lines, LocalDate.ofInstant(file.getValue(), ZoneOffset.UTC));
                if (reply != null) read.put(file.getKey(), reply);
            }
            current = Map.copyOf(read);
            modified = Map.copyOf(seen);
            log.info("Replies loaded from {}: {}", dir, read.keySet().stream().sorted().toList());
        } catch (IOException | RuntimeException e) {
            log.error("Replies folder {} can't be read, keeping the last replies: {}", dir, e.toString());
        }
    }
}
