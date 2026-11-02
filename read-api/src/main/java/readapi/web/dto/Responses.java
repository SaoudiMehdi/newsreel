package readapi.web.dto;

import readapi.domain.model.Activity;
import readapi.domain.model.Award;
import readapi.domain.model.Work;
import readapi.domain.model.Actor;
import readapi.domain.model.ActorIdPage;
import readapi.domain.model.ActorProfile;
import readapi.domain.model.Article;
import readapi.domain.model.BornToday;
import readapi.domain.model.DeadLetter;
import readapi.domain.model.DeadLetterPage;
import readapi.domain.model.DiedIn;
import readapi.domain.model.DiedOn;
import readapi.domain.model.FeedItem;
import readapi.domain.model.FeedPage;
import readapi.domain.model.MostRead;
import readapi.domain.model.NewsLink;
import readapi.domain.model.NewsPage;
import readapi.domain.model.Photo;
import readapi.domain.model.Related;
import readapi.domain.model.SearchResult;
import readapi.domain.model.SensitiveTopic;
import readapi.domain.model.Trend;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * The JSON the API returns: response records built from the domain model, so the wire
 * format can change without touching the domain. Nulls are written as null, never omitted.
 */
public final class Responses {

    private static final DateTimeFormatter MONTH_DAY = DateTimeFormatter.ofPattern("MM-dd");

    private Responses() {}

    /**
     * {@code summary}: a standfirst of at most 240 characters, or null (ADR-0061).
     * {@code sensitive}: about crime, health or private life, so shown without a face (ADR-0081).
     */
    public record NewsItem(String newsId, String title, String summary, String link, String source, Instant publishedAt,
                           String role, boolean sensitive) {
        static NewsItem of(NewsLink l) {
            return new NewsItem(l.newsId(), l.title(), l.summary(), l.link(), l.source(), l.publishedAt(),
                    l.role() == null ? null : l.role().name().toLowerCase(Locale.ROOT),
                    SensitiveTopic.in(l.title(), l.summary()));
        }

        static List<NewsItem> of(List<NewsLink> links) {
            return links.stream().map(NewsItem::of).toList();
        }
    }

    public record BornActor(String idActor, String name, String description, LocalDate birthDate, LocalDate deathDate,
                            Integer age, Integer sitelinks, List<NewsItem> news, String photo) {}

    public record BornTodayResponse(String date, int bornThatDay, int count, List<BornActor> actors) {
        public static BornTodayResponse of(BornToday b) {
            List<BornActor> actors = b.actors().stream()
                    .map(e -> new BornActor(e.actor().id(), e.actor().name(), e.actor().description(), e.actor().birthDate(),
                            e.actor().deathDate(), e.age(), e.actor().sitelinks(), NewsItem.of(e.news()), photoUrl(e.actor())))
                    .toList();
            return new BornTodayResponse(b.day().format(MONTH_DAY), b.bornThatDay(), actors.size(), actors);
        }
    }

    /** Consecutive days, each with its most notable actors (no news): the "this week" view. */
    public record BirthdaysResponse(String from, List<BornTodayResponse> byDay) {
        public static BirthdaysResponse of(List<BornToday> days) {
            List<BornTodayResponse> byDay = days.stream().map(BornTodayResponse::of).toList();
            return new BirthdaysResponse(byDay.isEmpty() ? null : byDay.get(0).date(), byDay);
        }
    }

    public record DiedActor(String idActor, String name, String description, LocalDate birthDate, LocalDate deathDate,
                            Integer ageAtDeath, int yearsAgo, Integer sitelinks, String photo) {}

    /** Actors who died on {@code date} (ADR-0052); {@code yearsAgo} counts to this year's date. */
    public record OnThisDayResponse(String date, int diedThatDay, int count, List<DiedActor> actors) {
        public static OnThisDayResponse of(DiedOn d) {
            List<DiedActor> actors = diedActors(d.actors());
            return new OnThisDayResponse(d.day().format(MONTH_DAY), d.diedThatDay(), actors.size(), actors);
        }
    }

    /** "Remembered in" (ADR-0088): the actors who died in {@code year}, most notable first. */
    public record DiedInResponse(int year, int diedThatYear, int count, List<DiedActor> actors) {
        public static DiedInResponse of(DiedIn d) {
            List<DiedActor> actors = diedActors(d.actors());
            return new DiedInResponse(d.year(), d.diedThatYear(), actors.size(), actors);
        }
    }

    private static List<DiedActor> diedActors(List<DiedOn.Entry> entries) {
        return entries.stream()
                .map(e -> new DiedActor(e.actor().id(), e.actor().name(), e.actor().description(), e.actor().birthDate(),
                        e.actor().deathDate(), e.ageAtDeath(), e.yearsAgo(), e.actor().sitelinks(), photoUrl(e.actor())))
                .toList();
    }

    /** {@code knownFor}: up to three works, best known first, possibly empty (ADR-0080). */
    public record ActorHit(String idActor, String name, String description, LocalDate birthDate, LocalDate deathDate,
                           Integer sitelinks, String photo, List<Work> knownFor) {
        static ActorHit of(Actor a) {
            return new ActorHit(a.id(), a.name(), a.description(), a.birthDate(), a.deathDate(), a.sitelinks(), photoUrl(a),
                    a.knownFor());
        }
    }

    /**
     * Actors whose name matches the query, most notable first; {@code approximate} when none
     * matched exactly and these are close spellings (ADR-0054).
     */
    public record SearchResponse(String query, boolean approximate, int count, List<ActorHit> actors) {
        public static SearchResponse of(String query, SearchResult result) {
            return new SearchResponse(query, result.approximate(), result.actors().size(),
                    result.actors().stream().map(ActorHit::of).toList());
        }
    }

    /**
     * An actor named in an article, with its current name (null if not indexed), role, and photo
     * URL (null without one, ADR-0070).
     */
    public record NamedActor(String idActor, String name, String role, String photo) {}

    /**
     * {@code sensitive}: about crime, health or private life (ADR-0081). Its actors then come
     * without a photo, so no page can put a face next to it.
     */
    public record FeedEntry(String newsId, String title, String summary, String link, String source, Instant publishedAt,
                            List<NamedActor> actors, boolean sensitive) {}

    /** The latest news across all actors (ADR-0051); {@code next} is the next page's {@code before}. */
    public record FeedResponse(int count, List<FeedEntry> news, String next) {
        public static FeedResponse of(FeedPage page, Function<String, Actor> names) {
            List<FeedEntry> news = page.items().stream()
                    .map(i -> {
                        boolean sensitive = SensitiveTopic.in(i.title(), i.summary());
                        return new FeedEntry(i.newsId(), i.title(), i.summary(), i.link(), i.source(), i.publishedAt(),
                                i.actors().stream().map(r -> namedActor(r, names.apply(r.id()), sensitive)).toList(),
                                sensitive);
                    })
                    .toList();
            return new FeedResponse(news.size(), news, page.next() == null ? null : page.next().token());
        }

        private static NamedActor namedActor(FeedItem.ActorRef ref, Actor actor, boolean sensitive) {
            return new NamedActor(ref.id(), actor == null ? null : actor.name(),
                    ref.role().name().toLowerCase(Locale.ROOT), sensitive ? null : photoUrl(actor));
        }
    }

    /**
     * {@code score}: recent articles weigh more, an actor's usual amount of news less (ADR-0055).
     * {@code rank} starts at 1. {@code previousRank} is the rank among all actors in the period ending
     * a day earlier, so it can be beyond the list (57 in a top 10); null if the actor had no news
     * then. {@code daily} counts the articles on each day, oldest first (ADR-0063). {@code headline}
     * is the newest article of the period about them, else the newest naming them (ADR-0070).
     */
    public record TrendingActor(int rank, String idActor, String name, String description, int about, int mentions,
                                double score, Integer previousRank, List<Integer> daily, String photo,
                                Headline headline) {}

    /**
     * The article behind a trend: enough for one line, with the publisher's link so the reason
     * can be followed to the story (the council review, 2026-10-17).
     */
    public record Headline(String newsId, String title, String link, String source, Instant publishedAt) {
        static Headline of(FeedItem item) {
            return item == null ? null
                    : new Headline(item.newsId(), item.title(), item.link(), item.source(), item.publishedAt());
        }
    }

    /** The actors most in the news over the last {@code days} days, by score (ADR-0051). */
    /** A past week's Newsreel 10 (ADR-0089): `previousRank` is the rank the week before. */
    public record WeekResponse(String week, LocalDate from, LocalDate to, List<TrendingActor> actors) {
        public static WeekResponse of(String week, LocalDate monday, List<Trend> trends, Function<String, Actor> names) {
            return new WeekResponse(week, monday, monday.plusDays(6), TrendingResponse.of(7, trends, names).actors());
        }
    }

    public record TrendingResponse(int days, List<TrendingActor> actors) {
        public static TrendingResponse of(int days, List<Trend> trends, Function<String, Actor> names) {
            List<TrendingActor> actors = new java.util.ArrayList<>();
            for (int i = 0; i < trends.size(); i++) {
                Trend t = trends.get(i);
                actors.add(new TrendingActor(i + 1, t.actorId(), nameOf(names, t.actorId()), descriptionOf(names, t.actorId()),
                        t.about(), t.mentions(), Math.round(t.score() * 100) / 100.0, t.previousRank(), t.daily(), photoUrl(names.apply(t.actorId())),
                        Headline.of(t.headline())));
            }
            return new TrendingResponse(days, actors);
        }
    }

    /**
     * Where an actor's photo is served, or null if they have no Commons file (ADR-0067). A file
     * Commons can't use still answers 404 there: the front end keeps a fallback for that.
     */
    static String photoUrl(Actor a) {
        return a == null || a.image() == null ? null : photoUrlOf(a.id());
    }

    private static String photoUrlOf(String actorId) {
        return "/api/actors/" + actorId + "/photo";
    }

    private static String nameOf(Function<String, Actor> names, String id) {
        Actor a = names.apply(id);
        return a == null ? null : a.name();
    }

    private static String descriptionOf(Function<String, Actor> names, String id) {
        Actor a = names.apply(id);
        return a == null ? null : a.description();
    }

    public record RelatedActor(String idActor, String name, String description, int together, String photo) {}

    /** The actors most often named in the same articles, over the last {@code days} days (ADR-0063). */
    public record RelatedResponse(String idActor, int days, List<RelatedActor> actors) {
        public static RelatedResponse of(String idActor, int days, List<Related> related, Function<String, Actor> names) {
            return new RelatedResponse(idActor, days, related.stream()
                    .map(r -> new RelatedActor(r.actorId(), nameOf(names, r.actorId()), descriptionOf(names, r.actorId()),
                            r.together(), photoUrl(names.apply(r.actorId()))))
                    .toList());
        }
    }

    /**
     * The actors most read about on English Wikipedia on {@code day} (ADR-0080), most read first;
     * {@code views} is that day's page views. Wikimedia's pageviews data is CC0.
     */
    public record MostReadResponse(LocalDate day, List<MostReadActor> actors) {
        public static MostReadResponse of(MostRead m, Function<String, Actor> names) {
            return new MostReadResponse(m.day(), m.actors().stream()
                    .map(e -> new MostReadActor(e.actorId(), nameOf(names, e.actorId()), descriptionOf(names, e.actorId()),
                            photoUrl(names.apply(e.actorId())), e.views()))
                    .toList());
        }
    }

    public record MostReadActor(String idActor, String name, String description, String photo, long views) {}

    /** What the About page shows: the size and age of the search index, and today's date (UTC). */
    public record StatusResponse(int actorsIndexed, Instant actorsIndexedAt, LocalDate today) {}

    /** Every actor's id, a page at a time, for the site's sitemap (ADR-0073). */
    public record ActorIdsResponse(List<String> ids, int page, int pages, int total, Instant asOf) {
        public static ActorIdsResponse of(ActorIdPage p) {
            return new ActorIdsResponse(p.ids(), p.page(), p.pages(), p.total(), p.asOf());
        }
    }

    /**
     * {@code photo} is null when there's none to show (ADR-0065); {@code reply} is null unless
     * the person has a published reply (ADR-0077).
     */
    public record ActorResponse(String idActor, String name, String description, LocalDate birthDate, LocalDate deathDate,
                                Integer age, Integer sitelinks, String imdbId, String tmdbId, PhotoResponse photo,
                                ReplyResponse reply, List<Work> knownFor, List<Award> awards) {
        public static ActorResponse of(ActorProfile p, Photo photo) {
            return new ActorResponse(p.actor().id(), p.actor().name(), p.actor().description(), p.actor().birthDate(),
                    p.actor().deathDate(),
                    p.age(), p.actor().sitelinks(), p.actor().imdbId(), p.actor().tmdbId(),
                    photo == null ? null : PhotoResponse.of(p.actor().id(), photo),
                    p.reply() == null ? null : new ReplyResponse(p.reply().text(), p.reply().date()),
                    p.actor().knownFor(), p.actor().awards());
        }
    }

    /** The person's reply, plain text with paragraphs separated by a blank line, and when it was published. */
    public record ReplyResponse(String text, LocalDate date) {}

    /**
     * Where the photo is served, and the credit to show with it: author (may be null), licence,
     * licence URL (may be null) and the file's page on Wikimedia Commons. All plain text.
     * {@code attribution} is the credit line the file asks for (null if none), shown instead of
     * the author; {@code personalityRights} is true when the person shown has rights over their
     * image beyond the licence (ADR-0077).
     */
    public record PhotoResponse(String url, String author, String licence, String licenceUrl, String source,
                                String attribution, boolean personalityRights) {
        static PhotoResponse of(String actorId, Photo p) {
            return new PhotoResponse(photoUrlOf(actorId), p.author(), p.licence(), p.licenceUrl(), p.sourceUrl(),
                    p.attribution(), p.personalityRights());
        }
    }

    /** {@code next} is the {@code before} value for the next page, or null on the last page. */
    public record ActorNewsResponse(String idActor, int count, List<NewsItem> news, String next) {
        public static ActorNewsResponse of(String idActor, NewsPage page) {
            return new ActorNewsResponse(idActor, page.news().size(), NewsItem.of(page.news()),
                    page.next() == null ? null : page.next().token());
        }
    }

    /** Stories per UTC day from {@code from} to {@code to} (today), oldest first (ADR-0077). */
    public record ActivityResponse(String idActor, int days, LocalDate from, LocalDate to, int total,
                                   List<Integer> perDay) {
        public static ActivityResponse of(String idActor, Activity a) {
            return new ActivityResponse(idActor, a.perDay().size(), a.from(), a.to(), a.total(), a.perDay());
        }
    }

    public record ArticleResponse(String id, String title, String summary, String link, String source, Instant publishedAt) {
        public static ArticleResponse of(Article a) {
            return new ArticleResponse(a.id(), a.title(), a.summary(), a.link(), a.source(), a.publishedAt());
        }
    }

    public record DeadLetterItem(String originalTopic, int originalPartition, long originalOffset, String originalKey,
                                 String originalValue, String exceptionClass, String exceptionMessage,
                                 String stackTrace, String consumerApp, Instant failedAt) {
        static DeadLetterItem of(DeadLetter d) {
            return new DeadLetterItem(d.originalTopic(), d.originalPartition(), d.originalOffset(), d.originalKey(),
                    d.originalValue(), d.exceptionClass(), d.exceptionMessage(), d.stackTrace(), d.consumerApp(),
                    d.failedAt());
        }
    }

    /** {@code retained}: all dead letters kept in the topic; {@code count}: those returned here. */
    public record DeadLettersResponse(long retained, int count, List<DeadLetterItem> deadLetters) {
        public static DeadLettersResponse of(DeadLetterPage page) {
            List<DeadLetterItem> items = page.letters().stream().map(DeadLetterItem::of).toList();
            return new DeadLettersResponse(page.retained(), items.size(), items);
        }
    }

    public record ErrorResponse(String error) {}
}
