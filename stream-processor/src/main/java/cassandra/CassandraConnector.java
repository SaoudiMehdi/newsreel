package cassandra;

import com.newsreel.common.config.AppConfig;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.config.DefaultDriverOption;
import com.datastax.oss.driver.api.core.config.DriverConfigLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.time.Duration;

/** One Cassandra session (driver 4.x, ADR-0048), opened by {@link #connectdb} and closed by {@link #close}. */
public class CassandraConnector implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CassandraConnector.class);

    /**
     * Keyspace every statement targets, from {@code cassandra.keyspace}. It is concatenated
     * into CQL (a keyspace can't be a bind parameter), so it is validated as a plain
     * Cassandra identifier up front instead of failing — or worse — mid-query.
     */
    public static final String KEYSPACE = validKeyspace(AppConfig.get("cassandra.keyspace", "newsreel"));

    /** Driver 4.x needs the local datacenter's name; a single node from the official image is "datacenter1". */
    private static final String DATACENTER = AppConfig.get("cassandra.datacenter", "datacenter1");

    /**
     * Per-request timeout. Driver 4.x defaults to 2 s, where 3.x allowed 12 s; schema changes
     * and writes to a small, busy node (the Compose stack, CI) can take longer than 2 s.
     * A timeout is still a transient failure, retried by CommitAfterWriteLoop.
     */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(AppConfig.getInt("cassandra.requestTimeoutSeconds", 12));

    private static String validKeyspace(String name) {
        if (!name.matches("[A-Za-z][A-Za-z0-9_]{0,47}")) {
            throw new ExceptionInInitializerError("Invalid cassandra.keyspace: '" + name + "'");
        }
        return name;
    }

    private CqlSession session;

    public void connectdb(String host, int port) {
        this.session = CqlSession.builder()
                .addContactPoint(new InetSocketAddress(host, port))
                .withLocalDatacenter(DATACENTER)
                .withConfigLoader(DriverConfigLoader.programmaticBuilder()
                        .withDuration(DefaultDriverOption.REQUEST_TIMEOUT, REQUEST_TIMEOUT)
                        .build())
                .build();
        log.info("Connected to Cassandra at {}:{} (datacenter {})", host, port, DATACENTER);
    }

    public CqlSession getSession() {
        return session;
    }

    @Override
    public void close() {
        if (session != null && !session.isClosed()) {
            session.close();
            log.info("Cassandra connection closed.");
        }
    }
}
