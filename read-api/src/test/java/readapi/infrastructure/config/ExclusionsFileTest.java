package readapi.infrastructure.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import readapi.domain.model.Exclusions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/** ADR-0075: the operator edits the file; the API picks it up within 30 s, without a restart. */
class ExclusionsFileTest {

    private Instant now = Instant.parse("2026-10-15T10:00:00Z");
    private final Clock clock = new Clock() {
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    };

    @Test
    void noSettingOrNoFileMeansNothingExcluded(@TempDir Path dir) {
        assertSame(Exclusions.NONE, new ExclusionsFile("", clock).get());
        assertSame(Exclusions.NONE, new ExclusionsFile(dir.resolve("missing.txt").toString(), clock).get());
    }

    @Test
    void anEditIsPickedUpAtTheNextCheck(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("exclusions.txt");
        Files.writeString(file, "actor Q1\n");
        ExclusionsFile exclusions = new ExclusionsFile(file.toString(), clock);
        assertEquals(Set.of("Q1"), exclusions.get().actors());

        Files.writeString(file, "actor Q1\nactor Q2\n");
        Files.setLastModifiedTime(file, FileTime.from(now.plusSeconds(5)));
        now = now.plusSeconds(10);
        assertEquals(Set.of("Q1"), exclusions.get().actors());   // not checked again yet
        now = now.plusSeconds(ExclusionsFile.CHECK_SECONDS);
        assertEquals(Set.of("Q1", "Q2"), exclusions.get().actors());
    }

    @Test
    void aFileSavedAsWindows1252StillApplies(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("exclusions.txt");
        Files.write(file, "# Mme Dupré\nactor Q7\n".getBytes(java.nio.charset.Charset.forName("windows-1252")));
        assertEquals(Set.of("Q7"), new ExclusionsFile(file.toString(), clock).get().actors());
    }

    @Test
    void aFileThatGoesAwayKeepsTheLastList(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("exclusions.txt");
        Files.writeString(file, "photo Q3\n");
        ExclusionsFile exclusions = new ExclusionsFile(file.toString(), clock);
        assertEquals(Set.of("Q3"), exclusions.get().photos());
        Files.delete(file);
        now = now.plusSeconds(ExclusionsFile.CHECK_SECONDS);
        assertEquals(Set.of("Q3"), exclusions.get().photos());
    }
}
