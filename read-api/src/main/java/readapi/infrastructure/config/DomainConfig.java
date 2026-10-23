package readapi.infrastructure.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import readapi.domain.model.Exclusions;
import readapi.domain.port.ActorReadStore;
import readapi.domain.port.DeadLetterReader;
import readapi.domain.port.ExcludingActorReadStore;
import readapi.domain.port.PageviewSource;
import readapi.domain.port.PhotoSource;
import readapi.domain.service.ActorSearchService;
import readapi.domain.service.ActorService;
import readapi.domain.service.BornTodayService;
import readapi.domain.service.DeadLetterService;
import readapi.domain.service.MostReadService;
import readapi.domain.service.NewsFeedService;
import readapi.domain.service.OnThisDayService;
import readapi.domain.service.PhotoService;

import java.time.Clock;
import java.util.Arrays;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Wires the framework-free domain services into Spring. The domain stays plain Java; this is
 * the only place that knows both. Every service reads the store as the public may see it
 * (ADR-0075): exclusions applied, publishers' summaries limited.
 */
@Configuration
public class DomainConfig {

    private final Supplier<Exclusions> exclusions;
    private final Set<String> headlineOnlySources;
    private final RepliesFolder replies;

    DomainConfig(@Value("${exclusions.file:}") String exclusionsFile,
                 @Value("${news.headlineOnlySources:variety.com,deadline.com,hollywoodreporter.com,indiewire.com}") String headlineOnlySources,
                 @Value("${replies.dir:}") String repliesDir) {
        this.exclusions = new ExclusionsFile(exclusionsFile);
        this.replies = new RepliesFolder(repliesDir);
        this.headlineOnlySources = Arrays.stream(headlineOnlySources.split(","))
                .map(String::strip).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
    }

    /** An actor who isn't excluded: checked on every answer, ahead of the indexes' and caches' rebuilds. */
    private boolean visible(String actorId) {
        return !exclusions.get().actors().contains(actorId);
    }

    private ActorReadStore shown(ActorReadStore store) {
        return new ExcludingActorReadStore(store, exclusions, headlineOnlySources);
    }

    /** "Today" is UTC, as everywhere in the pipeline; tests replace it with a fixed clock. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    BornTodayService bornTodayService(ActorReadStore store, Clock clock) {
        return new BornTodayService(shown(store), clock);
    }

    @Bean
    ActorService actorService(ActorReadStore store, Clock clock) {
        return new ActorService(shown(store), clock, replies);
    }

    @Bean
    ActorSearchService actorSearchService(ActorReadStore store, Clock clock) {
        return new ActorSearchService(shown(store), clock, this::visible);
    }

    /**
     * The feed, trending and related actors show only people still in the index (ADR-0079): someone
     * who left it (ADR-0074) keeps their stored news, but isn't named, ranked or used to show a
     * story. Until the index is first built, nobody is held back.
     */
    @Bean
    NewsFeedService newsFeedService(ActorReadStore store, Clock clock, ActorSearchService search) {
        return new NewsFeedService(shown(store), clock,
                id -> visible(id) && (search.refreshedAt() == null || search.byId(id) != null));
    }

    @Bean
    OnThisDayService onThisDayService(ActorSearchService index, Clock clock) {
        return new OnThisDayService(index, clock);
    }

    /** Wikipedia's most-read actors (ADR-0080): only people in the index, and not excluded. */
    @Bean
    MostReadService mostReadService(PageviewSource source, Clock clock, ActorSearchService search) {
        return new MostReadService(source, clock, id -> search.byId(id) != null);
    }

    @Bean
    PhotoService photoService(ActorReadStore store, PhotoSource source, Clock clock) {
        return new PhotoService(shown(store), source, clock);
    }

    @Bean
    DeadLetterService deadLetterService(DeadLetterReader reader) {
        return new DeadLetterService(reader);
    }
}
