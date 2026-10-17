package com.newsreel.common.config;

import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/** ADR-0075: the pipeline's reading of the exclusions file. */
public class ExclusionListTest {

    private static final String A = "a".repeat(64), B = "b".repeat(64);

    @Test
    public void parsesActorsArticlesAndLinksAndIgnoresTheRest() {
        ExclusionList.Entries e = ExclusionList.Entries.parse(List.of(
                "# comment", "actor Q1", "article " + A, "link " + B + " Q3  # wrong person", "photo Q9", "nonsense"));
        assertEquals(Set.of("Q1"), e.actors());
        assertEquals(Set.of(A), e.articles());
        assertFalse(e.links(B, "Q3"));
        assertTrue(e.links(B, "Q4"));
        assertFalse(e.links(A, "Q4"));
        assertFalse(e.links(B, "Q1"));
    }

    @Test
    public void unsetOrMissingExcludesNothing() {
        assertSame(ExclusionList.Entries.NONE, new ExclusionList("").current());
        assertSame(ExclusionList.Entries.NONE, new ExclusionList("does-not-exist.txt").current());
    }

    @Test
    public void anEditIsPickedUpAtTheNextCheck() throws Exception {
        Path file = Files.createTempFile("exclusions", ".txt");
        try {
            Files.writeString(file, "actor Q1\n");
            AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-10-15T10:00:00Z"));
            ExclusionList list = new ExclusionList(file.toString(), now::get);
            assertEquals(Set.of("Q1"), list.current().actors());

            Files.writeString(file, "actor Q2\n");
            Files.setLastModifiedTime(file, FileTime.from(now.get().plusSeconds(1)));
            now.set(now.get().plusSeconds(ExclusionList.CHECK_SECONDS));
            assertEquals(Set.of("Q2"), list.current().actors());
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test
    public void aFileSavedAsWindows1252StillApplies() throws Exception {
        // "Dupré" in a comment, saved by a Windows editor: the objection below it must still apply
        Path file = Files.createTempFile("exclusions", ".txt");
        try {
            Files.write(file, "# Mme Dupré, 2026-10-17\nactor Q7\n".getBytes(java.nio.charset.Charset.forName("windows-1252")));
            ExclusionList list = new ExclusionList(file.toString(), () -> Instant.parse("2026-10-17T10:00:00Z"));
            assertEquals(Set.of("Q7"), list.current().actors());
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test
    public void aByteOrderMarkDoesNotHideTheFirstLine() {
        assertEquals(Set.of("Q1"), ExclusionList.Entries.parse(List.of("\uFEFFactor Q1")).actors());
    }
}
