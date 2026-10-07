package cassandra;

import com.newsreel.common.config.AppConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class KeyspaceCreator {

    private static final Logger log = LoggerFactory.getLogger(KeyspaceCreator.class);

    public KeyspaceCreator() {
        String host = AppConfig.get("cassandra.host", "localhost");
        int    port = AppConfig.getInt("cassandra.port", 9042);
        try (CassandraConnector connector = new CassandraConnector()) {
            connector.connectdb(host, port);
            connector.getSession().execute(
                "CREATE KEYSPACE IF NOT EXISTS " + CassandraConnector.KEYSPACE + " WITH " +
                "replication = {'class':'SimpleStrategy','replication_factor':1}");
            log.info("Keyspace {} created (or already exists).", CassandraConnector.KEYSPACE);
        }
    }
}