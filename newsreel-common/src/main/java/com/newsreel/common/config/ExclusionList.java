package com.newsreel.common.config;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The operator's exclusions file (ADR-0075), as the pipeline reads it: people who objected
 * are never indexed or matched, articles taken down are never stored, and a wrong match is
 * never linked again. The read API reads the same file (with {@code photo} and {@code source}
 * lines too, which only it needs) through its own parser; the format is in ADR-0075 and the
 * README.
 *
 * {@code exclusions.file} (EXCLUSIONS_FILE) names it; unset, or missing, excludes nothing. A
 * long-running service calls {@link #current()}: the file is looked at again at most every
 * {@value #CHECK_SECONDS} s, and reloaded when it changed. Unknown or malformed lines are
 * ignored here; the read API logs them.
 */
public final class ExclusionList {

    public static final int CHECK_SECONDS = 30;
    private static final System.Logger LOG = System.getLogger(ExclusionList.class.getName());
    private static final Pattern ACTOR_ID = Pattern.compile("Q\\d{1,12}");
    private static final Pattern NEWS_ID = Pattern.compile("[0-9a-f]{64}");

    /** One reading of the file. */
    public record Entries(Set<String> actors, Set<String> articles, Set<String> links) {

        public static final Entries NONE = new Entries(Set.of(), Set.of(), Set.of());

        public static Entries parse(List<String> lines) {
            Set<String> actors = new HashSet<>(), articles = new HashSet<>(), links = new HashSet<>();
            for (String raw : lines) {
                // A byte-order mark (Windows editors add one) would hide the first line's keyword
                String[] p = raw.replace("\uFEFF", "").replaceFirst("#.*", "").strip().split("\\s+");
                if (p.length == 2 && p[0].equals("actor") && ACTOR_ID.matcher(p[1]).matches()) actors.add(p[1]);
                else if (p.length == 2 && p[0].equals("article") && NEWS_ID.matcher(p[1]).matches()) articles.add(p[1]);
                else if (p.length == 3 && p[0].equals("link") && NEWS_ID.matcher(p[1]).matches()
                        && ACTOR_ID.matcher(p[2]).matches()) links.add(p[1] + " " + p[2]);
            }
            return new Entries(Set.copyOf(actors), Set.copyOf(articles), Set.copyOf(links));
        }

        /** True when this article may be linked to this actor. */
        public boolean links(String newsId, String actorId) {
            return !actors.contains(actorId) && !articles.contains(newsId) && !links.contains(newsId + " " + actorId);
        }
    }

    private final Path path;
    private final Supplier<Instant> now;
    private volatile Entries current = Entries.NONE;
    private volatile Instant modified;
    private volatile Instant checked = Instant.EPOCH;

    public ExclusionList(String file) {
        this(file, Clock.systemUTC()::instant);
    }

    ExclusionList(String file, Supplier<Instant> now) {
        this.path = file == null || file.isBlank() ? null : Path.of(file);
        this.now = now;
    }

    /** From {@code exclusions.file}; excludes nothing when it isn't set. */
    public static ExclusionList fromConfig() {
        return new ExclusionList(AppConfig.get("exclusions.file", ""));
    }

    public Entries current() {
        if (path == null) return Entries.NONE;
        Instant t = now.get();
        if (Duration.between(checked, t).getSeconds() >= CHECK_SECONDS) {
            checked = t;
            reloadIfChanged();
        }
        return current;
    }

    /**
     * The file's lines as UTF-8, or as Windows-1252 when it was saved in that encoding (a name
     * such as "Dupré" in a comment, from a Windows editor): an objection must never be held back
     * because of how the file was saved.
     */
    static List<String> readLines(Path path) throws IOException {
        try {
            return Files.readAllLines(path, StandardCharsets.UTF_8);
        } catch (MalformedInputException e) {
            LOG.log(System.Logger.Level.WARNING, "Exclusions file {0} isn't UTF-8: read as Windows-1252; save it as UTF-8", path);
            return Files.readAllLines(path, Charset.forName("windows-1252"));
        }
    }

    private synchronized void reloadIfChanged() {
        try {
            if (!Files.exists(path)) {
                if (modified == null) LOG.log(System.Logger.Level.WARNING, "No exclusions file at {0}: nothing excluded", path);
                modified = Instant.EPOCH;   // warned once
                return;   // keep the last list
            }
            Instant m = Files.getLastModifiedTime(path).toInstant();
            if (m.equals(modified)) return;
            current = Entries.parse(readLines(path));
            modified = m;
            LOG.log(System.Logger.Level.INFO, "Exclusions loaded from {0}: {1} people, {2} articles, {3} links",
                    path, current.actors().size(), current.articles().size(), current.links().size());
        } catch (IOException e) {
            LOG.log(System.Logger.Level.ERROR, "Exclusions file {0} can't be read, keeping the last list: {1}", path, e);
        }
    }
}
