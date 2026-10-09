package readapi.infrastructure.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import readapi.domain.port.ActorReadStore;
import readapi.domain.port.DeadLetterReader;
import readapi.domain.port.PhotoSource;
import readapi.domain.service.ActorSearchService;
import readapi.domain.service.ActorService;
import readapi.domain.service.BornTodayService;
import readapi.domain.service.DeadLetterService;
import readapi.domain.service.NewsFeedService;
import readapi.domain.service.OnThisDayService;
import readapi.domain.service.PhotoService;

import java.time.Clock;

/**
 * Wires the framework-free domain services into Spring. The domain stays plain Java; this is
 * the only place that knows both.
 */
@Configuration
public class DomainConfig {

    /** "Today" is UTC, as everywhere in the pipeline; tests replace it with a fixed clock. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    BornTodayService bornTodayService(ActorReadStore store, Clock clock) {
        return new BornTodayService(store, clock);
    }

    @Bean
    ActorService actorService(ActorReadStore store, Clock clock) {
        return new ActorService(store, clock);
    }

    @Bean
    ActorSearchService actorSearchService(ActorReadStore store, Clock clock) {
        return new ActorSearchService(store, clock);
    }

    @Bean
    NewsFeedService newsFeedService(ActorReadStore store, Clock clock) {
        return new NewsFeedService(store, clock);
    }

    @Bean
    OnThisDayService onThisDayService(ActorSearchService index, Clock clock) {
        return new OnThisDayService(index, clock);
    }

    @Bean
    PhotoService photoService(ActorReadStore store, PhotoSource source, Clock clock) {
        return new PhotoService(store, source, clock);
    }

    @Bean
    DeadLetterService deadLetterService(DeadLetterReader reader) {
        return new DeadLetterService(reader);
    }
}
