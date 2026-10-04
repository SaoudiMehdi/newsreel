package readapi;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * The read API (ADR-0043): read-only JSON and the "Born Today" page over the serving tables.
 *
 * <pre>
 *   domain/          models, the ActorReadStore port, services: plain Java, no Spring or Cassandra
 *   infrastructure/  the Cassandra adapter (explicit CQL) and the Spring wiring
 *   web/             controller, response DTOs, JSON errors, headers
 * </pre>
 *
 * Configuration is in application.properties; every key can be overridden by an environment
 * variable (SERVER_PORT, SPRING_CASSANDRA_CONTACTPOINTS, ...).
 */
@SpringBootApplication
public class ReadApiApplication {

    public static void main(String[] args) {
        SpringApplication.run(ReadApiApplication.class, args);
    }
}
