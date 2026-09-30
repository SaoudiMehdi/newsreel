package cassandra;

/**
 * One-off setup: keyspace and tables. Idempotent (IF NOT EXISTS, and missing columns are
 * added). There is no seed data any more: the actor index comes from IndexSync and the
 * news from FeedPoller, both through Kafka (ADR-0037).
 */
public class SchemaInitializer {
    public static void main(String[] args) {
        new KeyspaceCreator();
        new TableCreator();
    }
}
