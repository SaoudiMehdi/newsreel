package util;

import com.opencsv.CSVWriter;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

public final class CsvFiles {

    private CsvFiles() {}

    /**
     * Replaces the file at {@code path} with {@code rows} (header included). Writes to a
     * temp file next to the target and moves it into place, so the target is never left
     * half-written, and a crash mid-crawl keeps the previous version instead of an empty
     * file. Pruning a file in place goes through here too, instead of writing a side copy
     * that then has to be renamed by hand.
     */
    public static void replace(String path, List<String[]> rows) throws IOException {
        Path target = Paths.get(path).toAbsolutePath();
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".tmp");
        try {
            try (Writer out = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8);
                 CSVWriter writer = new CSVWriter(out)) {
                writer.writeAll(rows);
            }
            try {
                Files.move(tmp, target, REPLACE_EXISTING, ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
