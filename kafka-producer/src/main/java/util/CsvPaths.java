package util;

import com.imdb.common.config.AppConfig;

/**
 * The CSV cache/seed files (ADR-0012), one constant per file. Every reader and writer in
 * this module goes through here, so there is one spelling of each path. Keys match the
 * stream-processor's config.properties. Paths are relative to the module directory,
 * which is where the README runs everything from.
 */
public final class CsvPaths {

    public static final String ACTORS       = AppConfig.get("csv.actors",      "src/main/resources/actor/mostPopularCelebs.csv");
    public static final String TOP_RATED    = AppConfig.get("csv.topRated",    "src/main/resources/movie/topRatedMovies.csv");
    public static final String MOVIES       = AppConfig.get("csv.movies",      "src/main/resources/movie/knownMovies.csv");
    public static final String ACTOR_MOVIES = AppConfig.get("csv.actorMovies", "src/main/resources/movie_actor/actorKnownFor.csv");
    public static final String FILMOGRAPHY  = AppConfig.get("csv.filmography", "src/main/resources/movie_actor/allFilmography.csv");

    private CsvPaths() {}
}
