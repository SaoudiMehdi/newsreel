package cassandra;

import com.newsreel.common.config.AppConfig;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public class TableCreator {

    private static final Logger log = LoggerFactory.getLogger(TableCreator.class);

    public TableCreator() {
        String host = AppConfig.get("cassandra.host", "localhost");
        int    port = AppConfig.getInt("cassandra.port", 9042);
        try (CassandraConnector connector = new CassandraConnector()) {
            connector.connectdb(host, port);

            // movies, topRatedMovies and actorMovies are no longer created: their only source
            // was the imdb8 CSV seed tier, removed in ADR-0037. Existing data is left in place.
            // birthPlace / gender existed only for imdb8 records; old tables keep the columns,
            // new ones don't get them.
            connector.getSession().execute(
                "CREATE TABLE IF NOT EXISTS " + CassandraConnector.KEYSPACE + ".actors " +
                "(idActor text, name text, birthDate text, " +
                "imdbId text, deathDate text, sitelinks text, tmdbId text, description text, image text, " +
                "knownFor text, awards text, " +
                "PRIMARY KEY (idActor))");
            // idActor is the Wikidata id and imdbId optional (ADR-0046). Tables created earlier
            // lack some of these columns, and CREATE IF NOT EXISTS doesn't add them, so add
            // any that are missing.
            addMissingColumns(connector, "actors", "imdbId", "deathDate", "sitelinks", "tmdbId", "description", "image");
            // ADR-0080: works and awards from Wikidata, as JSON text
            addMissingColumns(connector, "actors", "knownFor", "awards");

            // ADR-0032: "born today, most notable first" as one single-partition read.
            // sitelinks is an int here (not text, ADR-0008's default) so it sorts numerically.
            connector.getSession().execute(
                "CREATE TABLE IF NOT EXISTS " + CassandraConnector.KEYSPACE + ".actors_by_birthday " +
                "(monthDay text, sitelinks int, idActor text, name text, birthDate text, deathDate text, " +
                "description text, image text, " +
                "PRIMARY KEY ((monthDay), sitelinks, idActor)) " +
                "WITH CLUSTERING ORDER BY (sitelinks DESC, idActor ASC)");
            // The actor's description and Commons image, for the born-today cards.
            addMissingColumns(connector, "actors_by_birthday", "description", "image");

            // ADR-0033: articles matched by NewsMatcher. Replaces newsTable (per-actor imdb8
            // news with word-frequency tags), which is no longer written; existing data is
            // left in place rather than dropped.
            connector.getSession().execute(
                "CREATE TABLE IF NOT EXISTS " + CassandraConnector.KEYSPACE + ".news " +
                "(id text, link text, title text, summary text, source text, publishedAt text, " +
                "PRIMARY KEY (id))");

            // "Latest news for actor X" as one single-partition read. publishedAt is ISO-8601
            // UTC text, which sorts chronologically.
            connector.getSession().execute(
                "CREATE TABLE IF NOT EXISTS " + CassandraConnector.KEYSPACE + ".news_by_actor " +
                "(idActor text, publishedAt text, newsId text, title text, link text, source text, role text, summary text, " +
                "PRIMARY KEY ((idActor), publishedAt, newsId)) " +
                "WITH CLUSTERING ORDER BY (publishedAt DESC, newsId ASC)");
            // ADR-0039: subject or mentioned. Rows written before it have no role.
            addMissingColumns(connector, "news_by_actor", "role", "summary");

            // ADR-0051: the latest news across all actors, one partition per UTC day, newest
            // first. actors is "Q36301:subject Q123:mentioned"; the read API resolves names.
            connector.getSession().execute(
                "CREATE TABLE IF NOT EXISTS " + CassandraConnector.KEYSPACE + ".news_by_day " +
                "(day text, publishedAt text, newsId text, title text, link text, source text, actors text, summary text, " +
                "PRIMARY KEY ((day), publishedAt, newsId)) " +
                "WITH CLUSTERING ORDER BY (publishedAt DESC, newsId ASC)");
            // ADR-0061: a short standfirst in both list tables. Rows written before it have none.
            addMissingColumns(connector, "news_by_day", "summary");

            log.info("All tables created (or already exist).");
        }
    }

    private static void addMissingColumns(CassandraConnector connector, String table, String... columns) {
        // Read the columns from Cassandra's own schema table rather than the driver's metadata
        // cache, which refreshes asynchronously after DDL. Unquoted identifiers are stored
        // lower-case.
        Set<String> existing = new HashSet<>();
        for (Row row : connector.getSession().execute(SimpleStatement.newInstance(
                "SELECT column_name FROM system_schema.columns WHERE keyspace_name = ? AND table_name = ?",
                CassandraConnector.KEYSPACE.toLowerCase(Locale.ROOT), table.toLowerCase(Locale.ROOT)))) {
            existing.add(row.getString("column_name"));
        }
        for (String column : columns) {
            if (!existing.contains(column.toLowerCase(Locale.ROOT))) {
                connector.getSession().execute(
                    "ALTER TABLE " + CassandraConnector.KEYSPACE + "." + table + " ADD " + column + " text");
                log.info("Added column {}.{}", table, column);
            }
        }
    }
}