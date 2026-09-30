package cassandra;

import com.datastax.driver.core.Cluster;
import com.datastax.driver.core.Session;
import com.imdb.common.config.AppConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CassandraConnector implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CassandraConnector.class);

    /**
     * Keyspace every statement targets, from {@code cassandra.keyspace}. It is concatenated
     * into CQL (a keyspace can't be a bind parameter), so it is validated as a plain
     * Cassandra identifier up front instead of failing — or worse — mid-query.
     */
    public static final String KEYSPACE = validKeyspace(AppConfig.get("cassandra.keyspace", "imdb_keyspace2"));

    private static String validKeyspace(String name) {
        if (!name.matches("[A-Za-z][A-Za-z0-9_]{0,47}")) {
            throw new ExceptionInInitializerError("Invalid cassandra.keyspace: '" + name + "'");
        }
        return name;
    }

    private Cluster cluster;
    private Session session;

    public void connectdb(String host, int port) {
        this.cluster = Cluster.builder().addContactPoint(host).withPort(port).build();
        this.session = cluster.connect();
        log.info("Connected to Cassandra at {}:{}", host, port);
    }

    public Session getSession() {
        return session;
    }

    @Override
    public void close() {
        if (cluster != null && !cluster.isClosed()) {
            cluster.close();
            log.info("Cassandra connection closed.");
        }
    }
}