package readapi;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import readapi.domain.model.Actor;
import readapi.domain.model.DeadLetter;
import readapi.domain.model.FeedItem;
import readapi.domain.model.NewsLink;
import readapi.domain.model.Role;
import readapi.domain.port.ActorReadStore;
import readapi.domain.port.DeadLetterReader;
import readapi.domain.port.InMemoryActorReadStore;
import readapi.domain.port.InMemoryDeadLetterReader;
import readapi.domain.port.InMemoryPhotoSource;
import readapi.domain.port.InMemoryPageviewSource;
import readapi.domain.port.PageviewSource;
import readapi.domain.port.PhotoSource;

import java.time.Instant;
import java.time.LocalDate;
import java.time.MonthDay;
import java.time.ZoneOffset;
import java.util.List;

/**
 * Runs the real application on http://localhost:8080/api against in-memory sample data, with
 * Cassandra switched off: the API newsreel-web's dev server reads, without Docker. Test
 * scope, never shipped.
 *
 * <pre>
 *   mvn -q -f read-api/pom.xml exec:java -Dexec.classpathScope=test -Dexec.mainClass=readapi.DevServer
 * </pre>
 */
public final class DevServer {

    private DevServer() {}

    public static void main(String[] args) {
        // Serve the dead-letters page straight from the source folder, uncached, so an edit
        // shows on the next browser refresh; mvn may be started from the repository root or
        // from read-api/.
        String sources = java.nio.file.Files.isDirectory(java.nio.file.Path.of("read-api/src/main/resources/static"))
                ? "read-api/src/main/resources/static/" : "src/main/resources/static/";
        new SpringApplicationBuilder(ReadApiApplication.class, Samples.class)
                .profiles("dev")
                .properties(
                        "spring.web.resources.static-locations=file:" + sources + ",classpath:/static/",
                        "spring.web.resources.cache.period=0",
                        "spring.autoconfigure.exclude="
                                + "org.springframework.boot.cassandra.autoconfigure.CassandraAutoConfiguration,"
                                + "org.springframework.boot.cassandra.autoconfigure.health.CassandraHealthContributorAutoConfiguration,"
                                + "org.springframework.boot.cassandra.autoconfigure.health.CassandraReactiveHealthContributorAutoConfiguration,"
                                + "org.springframework.boot.data.cassandra.autoconfigure.DataCassandraAutoConfiguration,"
                                + "org.springframework.boot.data.cassandra.autoconfigure.DataCassandraReactiveAutoConfiguration,"
                                + "org.springframework.boot.data.cassandra.autoconfigure.DataCassandraRepositoriesAutoConfiguration,"
                                + "org.springframework.boot.data.cassandra.autoconfigure.DataCassandraReactiveRepositoriesAutoConfiguration")
                .run(args);
        System.out.println("Read API dev server with sample data: http://localhost:8080/api  (Ctrl+C to stop)");
        System.out.println("The website is newsreel-web: run its dev server against this one.");
    }

    /** Four actors born today (UTC), two of them in the news, one headline with markup; three died on this day. */
    @Configuration
    @Profile("dev")
    static class Samples {

        @Bean
        ActorReadStore store() {
            InMemoryActorReadStore store = new InMemoryActorReadStore();
            LocalDate today = LocalDate.now(ZoneOffset.UTC);
            Actor star = actor("Q0000215", "Sample Star", today.withYear(1946), null, 98);
            store.born.put(MonthDay.from(today), List.of(star,
                    actor("Q0000300", "Second Actor", today.withYear(1982), null, 64),
                    actor("Q0000400", "Late Legend", today.withYear(1923), LocalDate.of(2001, 5, 2), 40),
                    actor("Q0000500", "Quiet Name", today.withYear(1990), null, 7)));
            store.news.put("Q0000215", List.of(
                    news("a", "2026-10-04T09:00:00Z", "Sample Star cast in a new thriller", "variety.com", Role.SUBJECT),
                    news("b", "2026-10-03T09:00:00Z", "Festival lineup names 150 films, including one with Sample Star",
                            "indiewire.com", Role.MENTIONED)));
            store.news.put("Q0000300", List.of(
                    news("c", "2026-10-02T09:00:00Z", "<b>Second Actor</b> talks about the role (markup shown as text)",
                            "collider.com", Role.SUBJECT)));
            // The rest of the week, for /week, and an accented name, for search.
            store.born.put(MonthDay.from(today.plusDays(1)), List.of(
                    actor("Q0000600", "Penélope Ejemplo", today.plusDays(1).withYear(1974), null, 85),
                    actor("Q0000601", "Tomorrow Twin", today.plusDays(1).withYear(1990), null, 12)));
            store.born.put(MonthDay.from(today.plusDays(2)), List.of(
                    actor("Q0000700", "Anne Example", today.plusDays(2).withYear(1982), null, 77)));
            store.born.put(MonthDay.from(today.plusDays(3)), List.of(
                    actor("Q0000800", "Old Hollywood", today.plusDays(3).withYear(1899), LocalDate.of(1957, 1, 14), 61)));
            // 25 more articles for the star, so the actor page's "Load more" has something to load.
            List<NewsLink> starNews = new java.util.ArrayList<>(store.news.get("Q0000215"));
            for (int i = 1; i <= 25; i++) {
                starNews.add(news(Integer.toHexString(i), String.format("2026-09-%02dT09:00:00Z", 30 - i),
                        "Sample Star in archive story " + i, "deadline.com", i % 3 == 0 ? Role.SUBJECT : Role.MENTIONED));
            }
            store.news.put("Q0000215", starNews);
            // The cross-actor feed (news_by_day): 30 articles over the last days, newest first,
            // naming a few of the actors, so /news has days, "Load more" and a trending list.
            String[] cast = {"Q0000215", "Q0000300", "Q0000600", "Q0000700"};
            java.util.Map<LocalDate, List<FeedItem>> feed = new java.util.TreeMap<>(java.util.Comparator.reverseOrder());
            for (int i = 0; i < 30; i++) {
                Instant at = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.HOURS).minusSeconds(i * 3 * 3600L);
                String subject = cast[i % 3 == 0 ? 0 : i % cast.length];
                List<FeedItem.ActorRef> refs = new java.util.ArrayList<>(List.of(new FeedItem.ActorRef(subject, Role.SUBJECT)));
                if (i % 2 == 0 && !subject.equals(cast[1])) refs.add(new FeedItem.ActorRef(cast[1], Role.MENTIONED));
                feed.computeIfAbsent(at.atZone(ZoneOffset.UTC).toLocalDate(), d -> new java.util.ArrayList<>())
                        .add(new FeedItem(String.format("%064x", 1000 + i), at,
                                "Feed story " + (i + 1) + " about the sample cast", "https://example.com/feed/" + i,
                                i % 2 == 0 ? "variety.com" : "deadline.com", refs,
                                // A standfirst on most stories, as feeds give (ADR-0061).
                                i % 4 == 3 ? null : "A two-line standfirst for story " + (i + 1)
                                        + ", as the feed summarised it: who, what and why it matters."));
            }
            store.feed.putAll(feed);
            // Every actor has a profile, so every actor page opens; the star has external ids.
            store.born.values().forEach(day -> day.forEach(a -> store.actors.put(a.id(), a)));
            store.actors.put(star.id(), new Actor(star.id(), star.name(), star.birthDate(), null, 98, "nm0000215", "42",
                    star.description(), "Sample Star.jpg"));
            // Actors who died on today's date, for /on-this-day: a round anniversary, another, and no birth date.
            for (Actor a : List.of(
                    actor("Q0000900", "Silver Screen", LocalDate.of(1921, 3, 8), today.minusYears(30), 90),
                    actor("Q0000901", "Stage Veteran", LocalDate.of(1940, 7, 19), today.minusYears(7), 45),
                    new Actor("Q0000902", "Unknown Birth", null, today.minusYears(50), 3, null, null))) {
                store.actors.put(a.id(), a);
            }
            return store;
        }

        /** Wikipedia's most read yesterday (ADR-0080): the star, and an article about no actor. */
        @Bean
        PageviewSource pageviewSource() {
            InMemoryPageviewSource source = new InMemoryPageviewSource();
            LocalDate yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1);
            source.top.put(yesterday, List.of(new PageviewSource.TopArticle("Some_Event", 900_000),
                    new PageviewSource.TopArticle("Sample_Star", 250_000)));
            source.ids.put("Sample_Star", "Q0000215");
            return source;
        }

        /** The star has a photo (a 1x1 PNG), with a typical Commons credit. */
        @Bean
        PhotoSource photoSource() {
            return new InMemoryPhotoSource().with("Sample Star.jpg");
        }

        /** Two dead letters: a malformed article and an actor record with no value. */
        @Bean
        DeadLetterReader deadLetterReader() {
            InMemoryDeadLetterReader reader = new InMemoryDeadLetterReader();
            reader.letters.add(new DeadLetter("ActorTopic", 0, 7, "Q0000999", null, "java.lang.NullPointerException",
                    null, "java.lang.NullPointerException\n\tat ActorConsumer.lambda$run$0(ActorConsumer.java:116)",
                    "ActorConsumer", Instant.now().minusSeconds(7200)));
            reader.letters.add(new DeadLetter("NewsTopic", 1, 4182, "e2e-poison", "{this is not json <script>alert(1)</script>",
                    "org.json.JSONException", "A JSONObject text must begin with '{' at 1 [character 2 line 1]",
                    "org.json.JSONException: A JSONObject text must begin with '{'\n\tat org.json.JSONTokener.syntaxError(JSONTokener.java:503)",
                    "NewsMatcher", Instant.now().minusSeconds(600)));
            return reader;
        }

        private static Actor actor(String id, String name, LocalDate born, LocalDate died, int sitelinks) {
            // A Wikidata-style description, so pages show one as they will with real data.
            String description = (died == null ? "Sample actor (born " + born.getYear() + ")"
                    : "Sample actor (" + born.getYear() + "–" + died.getYear() + ")");
            return new Actor(id, name, born, died, sitelinks, null, null, description, null);
        }

        private static NewsLink news(String id, String at, String title, String source, Role role) {
            // 64 hex characters, like a real id (SHA-256 of the link): the paging cursor checks it.
            return new NewsLink(String.format("%64s", id).replace(' ', '0'), Instant.parse(at), title, "https://example.com/" + id, source, role);
        }
    }
}
