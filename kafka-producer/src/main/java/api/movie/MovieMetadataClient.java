package api.movie;

import api.ImdbApiClient;
import com.mashape.unirest.http.HttpResponse;
import com.mashape.unirest.http.JsonNode;
import com.opencsv.CSVReader;
import com.opencsv.exceptions.CsvException;
import org.json.JSONException;
import org.json.JSONObject;
import util.CsvFiles;
import util.CsvPaths;
import util.Movie;

import java.io.FileReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class MovieMetadataClient {

    private static final String BASE_URL = "https://imdb8.p.rapidapi.com/title/get-meta-data?ids=";

    private JSONObject dataJson;
    private final String movieId;

    public MovieMetadataClient(String movieId) {
        this.movieId = movieId;
        HttpResponse<JsonNode> response = ImdbApiClient.getResponseApi(BASE_URL + movieId);
        dataJson = response.getBody().getObject();
    }

    public Movie getMovie() {
        dataJson = (JSONObject) dataJson.get(movieId);
        try {
            String titleType = dataJson.getJSONObject("title").getString("titleType");
            if (!titleType.toLowerCase().contains("movie")) {
                System.out.println(movieId + " not a movie: " + titleType);
                return null;
            }
            String title     = dataJson.getJSONObject("title").getString("title");
            boolean canRate  = dataJson.getJSONObject("ratings").getBoolean("canRate");
            double rating    = canRate ? dataJson.getJSONObject("ratings").getDouble("rating") : 0;
            String releaseDate         = (String) dataJson.get("releaseDate");
            int runningTimeInMinutes   = dataJson.getJSONObject("title").getInt("runningTimeInMinutes");
            return new Movie(movieId, rating, titleType, title, canRate, releaseDate, runningTimeInMinutes);
        } catch (JSONException | ClassCastException e) {
            System.err.println("Failed to parse metadata for " + movieId + ": " + e.getMessage());
        }
        return null;
    }

    public static void saveAllMovies() {
        Map<String, Integer> allMovies = new HashMap<>();
        try {
            collectMovieIds(CsvPaths.ACTOR_MOVIES, 1, allMovies);
            collectMovieIds(CsvPaths.TOP_RATED, 1, allMovies);
            System.out.println("Total unique movies: " + allMovies.size());

            List<String[]> data = new ArrayList<>();
            data.add(new String[]{"id", "rate", "title", "canRate", "releaseDate", "runningTimeInMinutes"});
            for (String id : allMovies.keySet()) {
                Movie movie = new MovieMetadataClient(id).getMovie();
                if (movie != null) data.add(movie.toArray());
            }
            CsvFiles.replace(CsvPaths.MOVIES, data);
        } catch (IOException | CsvException e) {
            e.printStackTrace();
        }
    }

    /** Prunes the top-rated and known-for files, in place, to movies present in knownMovies.csv. */
    public static void deleteMoviesNotInList() {
        Map<String, Integer> allMovies = new HashMap<>();
        try {
            collectMovieIds(CsvPaths.MOVIES, 0, allMovies);

            filterInPlace(CsvPaths.TOP_RATED, allMovies, 1);
            filterInPlace(CsvPaths.ACTOR_MOVIES, allMovies, 1);
        } catch (IOException | CsvException e) {
            e.printStackTrace();
        }
    }

    /** Prunes, in place, the actors that have no row in actorKnownFor.csv. */
    public static void deleteCelebsWithoutMovie() {
        Map<String, Integer> allActors = new HashMap<>();
        try {
            collectMovieIds(CsvPaths.ACTOR_MOVIES, 0, allActors);

            filterInPlace(CsvPaths.ACTORS, allActors, 0);
        } catch (IOException | CsvException e) {
            e.printStackTrace();
        }
    }

    private static void collectMovieIds(String path, int colIndex, Map<String, Integer> target) throws IOException, CsvException {
        try (CSVReader reader = new CSVReader(new FileReader(path))) {
            List<String[]> rows = reader.readAll();
            for (int i = 1; i < rows.size(); i++) target.put(rows.get(i)[colIndex], 1);
        }
    }

    private static void filterInPlace(String path, Map<String, Integer> keep, int colIndex) throws IOException, CsvException {
        List<String[]> rows;
        try (CSVReader reader = new CSVReader(new FileReader(path))) {
            rows = reader.readAll();
        }
        List<String[]> filtered = new ArrayList<>();
        filtered.add(rows.get(0));
        for (int i = 1; i < rows.size(); i++) {
            if (keep.containsKey(rows.get(i)[colIndex])) filtered.add(rows.get(i));
        }
        CsvFiles.replace(path, filtered);
    }
}