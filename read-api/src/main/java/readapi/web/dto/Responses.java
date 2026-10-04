package readapi.web.dto;

import readapi.domain.model.ActorProfile;
import readapi.domain.model.Article;
import readapi.domain.model.BornToday;
import readapi.domain.model.NewsLink;
import readapi.domain.model.NewsPage;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * The JSON the API returns: response records built from the domain model, so the wire
 * format can change without touching the domain. Nulls are written as null, never omitted.
 */
public final class Responses {

    private static final DateTimeFormatter MONTH_DAY = DateTimeFormatter.ofPattern("MM-dd");

    private Responses() {}

    public record NewsItem(String newsId, String title, String link, String source, Instant publishedAt, String role) {
        static NewsItem of(NewsLink l) {
            return new NewsItem(l.newsId(), l.title(), l.link(), l.source(), l.publishedAt(),
                    l.role() == null ? null : l.role().name().toLowerCase(Locale.ROOT));
        }

        static List<NewsItem> of(List<NewsLink> links) {
            return links.stream().map(NewsItem::of).toList();
        }
    }

    public record BornActor(String idActor, String name, LocalDate birthDate, LocalDate deathDate, Integer age,
                            Integer sitelinks, List<NewsItem> news) {}

    public record BornTodayResponse(String date, int bornThatDay, int count, List<BornActor> actors) {
        public static BornTodayResponse of(BornToday b) {
            List<BornActor> actors = b.actors().stream()
                    .map(e -> new BornActor(e.actor().id(), e.actor().name(), e.actor().birthDate(), e.actor().deathDate(),
                            e.age(), e.actor().sitelinks(), NewsItem.of(e.news())))
                    .toList();
            return new BornTodayResponse(b.day().format(MONTH_DAY), b.bornThatDay(), actors.size(), actors);
        }
    }

    public record ActorResponse(String idActor, String name, LocalDate birthDate, LocalDate deathDate, Integer age,
                                Integer sitelinks, String wikidataId, String tmdbId) {
        public static ActorResponse of(ActorProfile p) {
            return new ActorResponse(p.actor().id(), p.actor().name(), p.actor().birthDate(), p.actor().deathDate(),
                    p.age(), p.actor().sitelinks(), p.actor().wikidataId(), p.actor().tmdbId());
        }
    }

    /** {@code next} is the {@code before} value for the next page, or null on the last page. */
    public record ActorNewsResponse(String idActor, int count, List<NewsItem> news, Instant next) {
        public static ActorNewsResponse of(String idActor, NewsPage page) {
            return new ActorNewsResponse(idActor, page.news().size(), NewsItem.of(page.news()), page.next());
        }
    }

    public record ArticleResponse(String id, String title, String summary, String link, String source, Instant publishedAt) {
        public static ArticleResponse of(Article a) {
            return new ArticleResponse(a.id(), a.title(), a.summary(), a.link(), a.source(), a.publishedAt());
        }
    }

    public record ErrorResponse(String error) {}
}
