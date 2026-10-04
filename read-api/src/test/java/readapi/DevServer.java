package readapi;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import readapi.domain.model.Actor;
import readapi.domain.model.DeadLetter;
import readapi.domain.model.NewsLink;
import readapi.domain.model.Role;
import readapi.domain.port.ActorReadStore;
import readapi.domain.port.DeadLetterReader;
import readapi.domain.port.InMemoryActorReadStore;
import readapi.domain.port.InMemoryDeadLetterReader;

import java.time.Instant;
import java.time.LocalDate;
import java.time.MonthDay;
import java.time.ZoneOffset;
import java.util.List;

/**
 * Runs the real application on http://localhost:8080/ against in-memory sample data, with
 * Cassandra switched off: for previewing the page without Docker. Test scope, never shipped.
 *
 * <pre>
 *   mvn -q -f read-api/pom.xml exec:java -Dexec.classpathScope=test -Dexec.mainClass=readapi.DevServer
 * </pre>
 */
public final class DevServer {

    private DevServer() {}

    public static void main(String[] args) {
        new SpringApplicationBuilder(ReadApiApplication.class, Samples.class)
                .profiles("dev")
                .properties(
                        "spring.autoconfigure.exclude="
                                + "org.springframework.boot.cassandra.autoconfigure.CassandraAutoConfiguration,"
                                + "org.springframework.boot.cassandra.autoconfigure.health.CassandraHealthContributorAutoConfiguration,"
                                + "org.springframework.boot.cassandra.autoconfigure.health.CassandraReactiveHealthContributorAutoConfiguration,"
                                + "org.springframework.boot.data.cassandra.autoconfigure.DataCassandraAutoConfiguration,"
                                + "org.springframework.boot.data.cassandra.autoconfigure.DataCassandraReactiveAutoConfiguration,"
                                + "org.springframework.boot.data.cassandra.autoconfigure.DataCassandraRepositoriesAutoConfiguration,"
                                + "org.springframework.boot.data.cassandra.autoconfigure.DataCassandraReactiveRepositoriesAutoConfiguration")
                .run(args);
        System.out.println("Read API dev server with sample data: http://localhost:8080/  (Ctrl+C to stop)");
    }

    /** Four actors born today (UTC), two of them in the news; one headline contains markup. */
    @Configuration
    @Profile("dev")
    static class Samples {

        @Bean
        ActorReadStore store() {
            InMemoryActorReadStore store = new InMemoryActorReadStore();
            LocalDate today = LocalDate.now(ZoneOffset.UTC);
            Actor star = actor("nm0000215", "Sample Star", today.withYear(1946), null, 98);
            store.born.put(MonthDay.from(today), List.of(star,
                    actor("nm0000300", "Second Actor", today.withYear(1982), null, 64),
                    actor("nm0000400", "Late Legend", today.withYear(1923), LocalDate.of(2001, 5, 2), 40),
                    actor("nm0000500", "Quiet Name", today.withYear(1990), null, 7)));
            store.news.put("nm0000215", List.of(
                    news("a", "2026-10-04T09:00:00Z", "Sample Star cast in a new thriller", "variety.com", Role.SUBJECT),
                    news("b", "2026-10-03T09:00:00Z", "Festival lineup names 150 films, including one with Sample Star",
                            "indiewire.com", Role.MENTIONED)));
            store.news.put("nm0000300", List.of(
                    news("c", "2026-10-02T09:00:00Z", "<b>Second Actor</b> talks about the role (markup shown as text)",
                            "collider.com", Role.SUBJECT)));
            store.actors.put(star.id(), new Actor(star.id(), star.name(), star.birthDate(), null, 98, "Q1", "42"));
            return store;
        }

        /** Two dead letters: a malformed article and an actor record with no value. */
        @Bean
        DeadLetterReader deadLetterReader() {
            InMemoryDeadLetterReader reader = new InMemoryDeadLetterReader();
            reader.letters.add(new DeadLetter("ActorTopic", 0, 7, "nm0000999", null, "java.lang.NullPointerException",
                    null, "java.lang.NullPointerException\n\tat ActorConsumer.lambda$run$0(ActorConsumer.java:116)",
                    "ActorConsumer", Instant.now().minusSeconds(7200)));
            reader.letters.add(new DeadLetter("NewsTopic", 1, 4182, "e2e-poison", "{this is not json <script>alert(1)</script>",
                    "org.json.JSONException", "A JSONObject text must begin with '{' at 1 [character 2 line 1]",
                    "org.json.JSONException: A JSONObject text must begin with '{'\n\tat org.json.JSONTokener.syntaxError(JSONTokener.java:503)",
                    "NewsMatcher", Instant.now().minusSeconds(600)));
            return reader;
        }

        private static Actor actor(String id, String name, LocalDate born, LocalDate died, int sitelinks) {
            return new Actor(id, name, born, died, sitelinks, null, null);
        }

        private static NewsLink news(String id, String at, String title, String source, Role role) {
            return new NewsLink(id.repeat(64), Instant.parse(at), title, "https://example.com/" + id, source, role);
        }
    }
}
