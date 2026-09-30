package cassandra;

import com.datastax.driver.core.TableMetadata;
import com.imdb.common.config.AppConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

public class TableCreator {

    private static final Logger log = LoggerFactory.getLogger(TableCreator.class);

    public TableCreator() {
        String host = AppConfig.get("cassandra.host", "localhost");
        int    port = AppConfig.getInt("cassandra.port", 9042);
        try (CassandraConnector connector = new CassandraConnector()) {
            connector.connectdb(host, port);

            connector.getSession().execute(
                "CREATE TABLE IF NOT EXISTS " + CassandraConnector.KEYSPACE + ".movies " +
                "(idMovie text, rating text, title text, releaseDate text, runningTimeInMinutes text, " +
                "PRIMARY KEY (idMovie))");

            connector.getSession().execute(
                "CREATE TABLE IF NOT EXISTS " + CassandraConnector.KEYSPACE + ".topRatedMovies " +
                "(idMovie text, ranking text, PRIMARY KEY (idMovie))");

            connector.getSession().execute(
                "CREATE TABLE IF NOT EXISTS " + CassandraConnector.KEYSPACE + ".actors " +
                "(idActor text, name text, birthDate text, birthPlace text, gender text, " +
                "wikidataId text, deathDate text, sitelinks text, tmdbId text, " +
                "PRIMARY KEY (idActor))");
            // Tables created before ADR-0032 lack the index columns; CREATE IF NOT EXISTS
            // doesn't add them, so add any that are missing.
            addMissingColumns(connector, "actors", "wikidataId", "deathDate", "sitelinks", "tmdbId");

            // ADR-0032: "born today, most notable first" as one single-partition read.
            // sitelinks is an int here (not text, ADR-0008's default) so it sorts numerically.
            connector.getSession().execute(
                "CREATE TABLE IF NOT EXISTS " + CassandraConnector.KEYSPACE + ".actors_by_birthday " +
                "(monthDay text, sitelinks int, idActor text, name text, birthDate text, deathDate text, " +
                "PRIMARY KEY ((monthDay), sitelinks, idActor)) " +
                "WITH CLUSTERING ORDER BY (sitelinks DESC, idActor ASC)");

            connector.getSession().execute(
                "CREATE TABLE IF NOT EXISTS " + CassandraConnector.KEYSPACE + ".actorMovies " +
                "(idActor text, idMovie text, PRIMARY KEY (idActor, idMovie))");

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
                "(idActor text, publishedAt text, newsId text, title text, link text, source text, " +
                "PRIMARY KEY ((idActor), publishedAt, newsId)) " +
                "WITH CLUSTERING ORDER BY (publishedAt DESC, newsId ASC)");

            log.info("All tables created (or already exist).");
        }
    }

    private static void addMissingColumns(CassandraConnector connector, String table, String... columns) {
        TableMetadata metadata = connector.getSession().getCluster().getMetadata()
                .getKeyspace(CassandraConnector.KEYSPACE).getTable(table);
        for (String column : columns) {
            // Unquoted CQL identifiers are stored lower-case.
            if (metadata.getColumn(column.toLowerCase(Locale.ROOT)) == null) {
                connector.getSession().execute(
                    "ALTER TABLE " + CassandraConnector.KEYSPACE + "." + table + " ADD " + column + " text");
                log.info("Added column {}.{}", table, column);
            }
        }
    }
}