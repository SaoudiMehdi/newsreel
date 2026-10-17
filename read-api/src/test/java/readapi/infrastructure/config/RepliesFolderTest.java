package readapi.infrastructure.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import readapi.domain.model.Reply;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-0077: a reply is published by adding a file; the API shows it within 30 s, without a restart. */
class RepliesFolderTest {

    private Instant now = Instant.parse("2026-10-17T10:00:00Z");
    private final Clock clock = new Clock() {
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    };

    @Test
    void noSettingOrNoFolderMeansNoReplies(@TempDir Path dir) {
        assertTrue(new RepliesFolder("", clock).apply("Q1").isEmpty());
        assertTrue(new RepliesFolder(dir.resolve("missing").toString(), clock).apply("Q1").isEmpty());
    }

    @Test
    void aFileIsTheReplyOfThePersonItIsNamedAfter(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("Q36301.txt"), "Date: 2026-10-16\n\nFirst paragraph.\n\n\nSecond one.\n");
        Files.writeString(dir.resolve("notes.txt"), "not a reply");

        RepliesFolder replies = new RepliesFolder(dir.toString(), clock);

        assertEquals(Optional.of(new Reply("First paragraph.\n\nSecond one.", LocalDate.parse("2026-10-16"))),
                replies.apply("Q36301"));
        assertTrue(replies.apply("Q1").isEmpty());
    }

    @Test
    void addingAndRemovingAFileIsPickedUpAtTheNextCheck(@TempDir Path dir) throws Exception {
        RepliesFolder replies = new RepliesFolder(dir.toString(), clock);
        assertTrue(replies.apply("Q2").isEmpty());

        Path file = dir.resolve("Q2.txt");
        Files.writeString(file, "My reply.");
        Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-10-15T08:00:00Z")));
        now = now.plusSeconds(10);
        assertTrue(replies.apply("Q2").isEmpty(), "not checked again yet");
        now = now.plusSeconds(RepliesFolder.CHECK_SECONDS);
        Reply reply = replies.apply("Q2").orElseThrow();
        assertEquals("My reply.", reply.text());
        assertEquals(LocalDate.parse("2026-10-15"), reply.date(), "no date line: the file's date");

        Files.delete(file);
        now = now.plusSeconds(RepliesFolder.CHECK_SECONDS);
        assertTrue(replies.apply("Q2").isEmpty());
    }

    @Test
    void aReplySavedAsWindows1252IsStillShown(@TempDir Path dir) throws Exception {
        Files.write(dir.resolve("Q5.txt"), "Je réponds.".getBytes(java.nio.charset.Charset.forName("windows-1252")));
        Files.writeString(dir.resolve("Q6.txt"), "Another reply.");

        RepliesFolder replies = new RepliesFolder(dir.toString(), clock);

        assertEquals("Je réponds.", replies.apply("Q5").orElseThrow().text());
        assertEquals("Another reply.", replies.apply("Q6").orElseThrow().text(), "the other files still load");
    }

    @Test
    void anEmptyFileOrABadDateLine() {
        assertNull(Reply.parse(List.of("Date: 2026-10-01", "", "  "), LocalDate.EPOCH));
        Reply r = Reply.parse(List.of("﻿Date: soon", "Text."), LocalDate.parse("2026-10-02"));
        assertEquals(new Reply("Text.", LocalDate.parse("2026-10-02")), r);
    }
}
