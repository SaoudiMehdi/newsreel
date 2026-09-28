package util;

import com.opencsv.CSVReader;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileReader;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

public class CsvFilesTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static List<String[]> read(File file) throws Exception {
        try (CSVReader reader = new CSVReader(new FileReader(file))) {
            return reader.readAll();
        }
    }

    @Test
    public void replacesExistingContentInsteadOfAppending() throws Exception {
        File file = new File(tmp.getRoot(), "actors.csv");
        CsvFiles.replace(file.getPath(), Arrays.asList(new String[]{"id"}, new String[]{"a"}, new String[]{"b"}));

        CsvFiles.replace(file.getPath(), Arrays.asList(new String[]{"id"}, new String[]{"a"}));

        List<String[]> rows = read(file);
        assertEquals(2, rows.size());
        assertArrayEquals(new String[]{"id"}, rows.get(0));
        assertArrayEquals(new String[]{"a"}, rows.get(1));
    }

    @Test
    public void createsMissingParentDirectories() throws Exception {
        File file = new File(tmp.getRoot(), "movie_actor/allFilmography.csv");

        CsvFiles.replace(file.getPath(), Arrays.asList(new String[]{"Actor_id", "Movie_id"}, new String[]{"nm1", "tt1"}));

        assertEquals(2, read(file).size());
    }

    @Test
    public void leavesNoTempFilesBehind() throws Exception {
        File file = new File(tmp.getRoot(), "topRatedMovies.csv");

        CsvFiles.replace(file.getPath(), Arrays.<String[]>asList(new String[]{"Ranking", "Movie_id"}));
        CsvFiles.replace(file.getPath(), Arrays.<String[]>asList(new String[]{"Ranking", "Movie_id"}));

        assertArrayEquals(new String[]{"topRatedMovies.csv"}, tmp.getRoot().list());
    }
}
