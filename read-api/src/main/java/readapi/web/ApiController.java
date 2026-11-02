package readapi.web;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import readapi.domain.model.PageCursor;
import readapi.domain.model.PhotoImage;
import readapi.domain.model.Role;
import readapi.domain.service.ActorSearchService;
import readapi.domain.service.ActorService;
import readapi.domain.service.BornTodayService;
import readapi.domain.service.MostReadService;
import readapi.domain.service.NewsFeedService;
import readapi.domain.service.OnThisDayService;
import readapi.domain.service.PhotoService;
import readapi.web.dto.Responses.ActivityResponse;
import readapi.web.dto.Responses.ActorIdsResponse;
import readapi.web.dto.Responses.ActorNewsResponse;
import readapi.web.dto.Responses.ActorResponse;
import readapi.web.dto.Responses.ArticleResponse;
import readapi.web.dto.Responses.BirthdaysResponse;
import readapi.web.dto.Responses.DiedInResponse;
import readapi.web.dto.Responses.WeekResponse;
import readapi.web.dto.Responses.BornTodayResponse;
import readapi.web.dto.Responses.ErrorResponse;
import readapi.web.dto.Responses.FeedResponse;
import readapi.web.dto.Responses.MostReadResponse;
import readapi.web.dto.Responses.RelatedResponse;
import readapi.web.dto.Responses.OnThisDayResponse;
import readapi.web.dto.Responses.SearchResponse;
import readapi.web.dto.Responses.StatusResponse;
import readapi.web.dto.Responses.TrendingResponse;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.MonthDay;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.IsoFields;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Read-only JSON endpoints (ADR-0043). HTTP only: parameters are validated and parsed into
 * typed values here (a bad one is a 400 with a message), then the domain services do the
 * work and the result is mapped to a response record.
 */
@RestController
@RequestMapping("/api")
class ApiController {

    private static final Pattern MONTH_DAY = Pattern.compile("(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])");
    private static final Pattern ACTOR_ID = Pattern.compile("Q\\d{1,12}"); // a Wikidata item id (ADR-0046)
    private static final Pattern NEWS_ID = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern ISO_WEEK = Pattern.compile("(\\d{4})-W(\\d{2})"); // The Newsreel 10's archive (ADR-0089)
    private static final int MAX_QUERY_LENGTH = 60;
    static final int IDS_PER_PAGE = 10_000;
    private static final Instant EARLIEST = Instant.parse("1970-01-01T00:00:00Z"), LATEST = Instant.parse("9999-12-31T23:59:59Z");
    private static final String BEFORE_FORMAT =
            "before must be the next value of the previous page, or a timestamp such as 2026-10-04T08:00:00Z";

    private final BornTodayService bornToday;
    private final ActorService actors;
    private final ActorSearchService search;
    private final NewsFeedService feed;
    private final OnThisDayService onThisDay;
    private final PhotoService photos;
    private final MostReadService mostRead;

    ApiController(BornTodayService bornToday, ActorService actors, ActorSearchService search, NewsFeedService feed,
                  OnThisDayService onThisDay, PhotoService photos, MostReadService mostRead) {
        this.bornToday = bornToday;
        this.actors = actors;
        this.search = search;
        this.feed = feed;
        this.onThisDay = onThisDay;
        this.photos = photos;
        this.mostRead = mostRead;
    }

    @GetMapping("/born-today")
    BornTodayResponse bornToday(@RequestParam(required = false) String date,
                                @RequestParam(required = false) String inNews,
                                @RequestParam(required = false) String limit,
                                @RequestParam(required = false) String newsPerActor) {
        MonthDay day = date == null ? null : monthDay(date);
        return BornTodayResponse.of(bornToday.bornOn(day, Boolean.parseBoolean(inNews),
                intParam("limit", limit, 50, 1, 500), intParam("newsPerActor", newsPerActor, 3, 0, 10)));
    }

    /** The "this week" view: {@code days} days from {@code from} (default today), most notable actors first. */
    @GetMapping("/birthdays")
    BirthdaysResponse birthdays(@RequestParam(required = false) String from,
                                @RequestParam(required = false) String days,
                                @RequestParam(required = false) String perDay) {
        MonthDay start = from == null ? null : monthDay(from);
        return BirthdaysResponse.of(bornToday.days(start, intParam("days", days, 7, 1, 14),
                intParam("perDay", perDay, 8, 1, 50)));
    }

    /** "On this day" (ADR-0052): actors who died on {@code date} (default today), most notable first. */
    @GetMapping("/on-this-day")
    OnThisDayResponse onThisDay(@RequestParam(required = false) String date,
                                @RequestParam(required = false) String limit) {
        MonthDay day = date == null ? null : monthDay(date);
        return OnThisDayResponse.of(onThisDay.diedOn(day, intParam("limit", limit, 50, 1, 500)));
    }

    /** "Remembered in" (ADR-0088): actors who died in {@code year} (default this year), most notable first. */
    @GetMapping("/died-in")
    DiedInResponse diedIn(@RequestParam(required = false) String year,
                          @RequestParam(required = false) String limit) {
        Integer y = year == null ? null : intParam("year", year, 0, 1800, 2200);
        return DiedInResponse.of(onThisDay.diedIn(y, intParam("limit", limit, 500, 1, 1000)));
    }

    /** Actors by name (ADR-0050): each word of {@code q} starts a word of the name, most notable first. */
    @GetMapping("/search")
    SearchResponse search(@RequestParam(required = false) String q,
                          @RequestParam(required = false) String limit) {
        String query = q == null ? "" : q.strip();
        if (query.length() < ActorSearchService.MIN_QUERY_LENGTH || query.length() > MAX_QUERY_LENGTH) {
            throw badRequest("q must be " + ActorSearchService.MIN_QUERY_LENGTH + " to " + MAX_QUERY_LENGTH + " characters");
        }
        return SearchResponse.of(query, search.search(query, intParam("limit", limit, 8, 1, 20)));
    }

    /** The latest news across all actors, newest first (ADR-0051); page with {@code before = next}. */
    @GetMapping("/news")
    FeedResponse news(@RequestParam(required = false) String before,
                      @RequestParam(required = false) String limit) {
        return FeedResponse.of(feed.latest(cursor(before), intParam("limit", limit, 20, 1, 50)), search::byId);
    }

    /** The actors most in the news over the last {@code days} days (ADR-0051). */
    @GetMapping("/trending")
    TrendingResponse trending(@RequestParam(required = false) String days,
                              @RequestParam(required = false) String limit) {
        int d = intParam("days", days, 7, 1, 14);
        return TrendingResponse.of(d, feed.trending(d, intParam("limit", limit, 10, 1, 30)), search::byId);
    }

    /**
     * A past week's Newsreel 10 (ADR-0089), {@code week} as ISO "2026-W44": 404 for a week not
     * over yet or older than the archive.
     */
    @GetMapping("/trending/week")
    WeekResponse trendingWeek(@RequestParam(required = false) String week,
                              @RequestParam(required = false) String limit) {
        LocalDate monday = isoWeek(week);
        var trends = feed.week(monday, intParam("limit", limit, 10, 1, 30));
        if (trends == null) throw new ApiException(HttpStatus.NOT_FOUND, "No ranking for week " + week);
        return WeekResponse.of(week, monday, trends, search::byId);
    }

    /** "2026-W44" to its Monday; a 400 for anything else, or a week the year doesn't have. */
    private static LocalDate isoWeek(String week) {
        Matcher m = week == null ? null : ISO_WEEK.matcher(week);
        if (m != null && m.matches()) {
            int year = Integer.parseInt(m.group(1));
            int w = Integer.parseInt(m.group(2));
            LocalDate jan4 = LocalDate.of(year, 1, 4);   // always in week 1
            if (w >= 1 && w <= jan4.range(IsoFields.WEEK_OF_WEEK_BASED_YEAR).getMaximum()) {
                return jan4.with(IsoFields.WEEK_OF_WEEK_BASED_YEAR, w).with(DayOfWeek.MONDAY);
            }
        }
        throw badRequest("week must be an ISO week such as 2026-W44");
    }

    /** The actors most read about on English Wikipedia yesterday (ADR-0080), next to the news. */
    @GetMapping("/most-read")
    MostReadResponse mostRead(@RequestParam(required = false) String limit) {
        return MostReadResponse.of(mostRead.mostRead(intParam("limit", limit, 10, 1, 20)), search::byId);
    }

    @GetMapping("/status")
    StatusResponse status() {
        return new StatusResponse(search.size(), search.refreshedAt(), bornToday.today());
    }

    /**
     * Every actor's id, {@value #IDS_PER_PAGE} per page, most notable first (ADR-0073): one
     * page is one sitemap file. 503 until the search index is first built, since an empty
     * list would read as "no actors".
     */
    @GetMapping("/actors/ids")
    ResponseEntity<?> actorIds(@RequestParam(required = false) String page) {
        int p = intParam("page", page, 0, 0, 1_000_000);
        if (search.refreshedAt() == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "60")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new ErrorResponse("The actor index is still being built; try again in a minute"));
        }
        return ResponseEntity.ok(ActorIdsResponse.of(search.ids(p, IDS_PER_PAGE)));
    }

    @GetMapping("/actors/{id}")
    ActorResponse actor(@PathVariable String id) {
        requireActorId(id);
        return actors.profile(id).map(p -> ActorResponse.of(p, photos.credit(p.actor()).orElse(null)))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "No actor " + id));
    }

    /**
     * The actor's photo, from Wikimedia Commons via this server (ADR-0065); 404 if there's none.
     * Its credit is in the actor's profile, and must be shown with it. Browsers keep it a day:
     * a photo removed at someone's request (ADR-0075) leaves their cache within a day.
     */
    @GetMapping("/actors/{id}/photo")
    ResponseEntity<byte[]> photo(@PathVariable String id) {
        requireActorId(id);
        PhotoImage image = photos.image(id)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "No photo for " + id));
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(image.contentType()))
                .cacheControl(CacheControl.maxAge(Duration.ofDays(1)).cachePublic())
                .body(image.bytes());
    }

    /** The actors most often named in the same articles as this one (ADR-0063). */
    @GetMapping("/actors/{id}/related")
    RelatedResponse related(@PathVariable String id, @RequestParam(required = false) String limit) {
        requireActorId(id);
        return RelatedResponse.of(id, NewsFeedService.RELATED_DAYS, feed.related(id, intParam("limit", limit, 8, 1, 20)), search::byId);
    }

    @GetMapping("/actors/{id}/news")
    ActorNewsResponse actorNews(@PathVariable String id,
                                @RequestParam(required = false) String role,
                                @RequestParam(required = false) String limit,
                                @RequestParam(required = false) String before) {
        requireActorId(id);
        return ActorNewsResponse.of(id, actors.news(id, role(role), intParam("limit", limit, 20, 1, 100), cursor(before)));
    }

    /** The actor's stories per day over the last {@code days} days, oldest first, today last (ADR-0077). */
    @GetMapping("/actors/{id}/activity")
    ActivityResponse activity(@PathVariable String id, @RequestParam(required = false) String days) {
        requireActorId(id);
        return ActivityResponse.of(id, actors.activity(id, intParam("days", days, 30, 1, 90)));
    }

    @GetMapping("/news/{id}")
    ArticleResponse article(@PathVariable String id) {
        if (!NEWS_ID.matcher(id).matches()) throw badRequest("news id must be a 64-character hex id");
        return actors.article(id).map(ArticleResponse::of)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "No article " + id));
    }

    // ------------------------------------------------------------------ parameter parsing

    private static MonthDay monthDay(String value) {
        if (!MONTH_DAY.matcher(value).matches()) throw badRequest("date must be MM-DD, e.g. 10-04");
        try {
            return MonthDay.parse("--" + value);
        } catch (DateTimeParseException e) {
            throw badRequest("date must be a real day, e.g. 10-04");
        }
    }

    private static Role role(String value) {
        if (value == null) return null;
        return switch (value) {
            case "subject" -> Role.SUBJECT;
            case "mentioned" -> Role.MENTIONED;
            default -> throw badRequest("role must be subject or mentioned");
        };
    }

    /**
     * A page cursor (ADR-0056): the {@code next} value of the previous page,
     * "2026-10-04T08:00:00Z~<newsId>", or just a time for everything strictly before it.
     */
    private static PageCursor cursor(String value) {
        if (value == null) return null;
        String id = PageCursor.idPart(value);
        if (id != null && !NEWS_ID.matcher(id).matches()) throw badRequest(BEFORE_FORMAT);
        Instant at;
        try {
            at = DateTimeFormatter.ISO_INSTANT.parse(PageCursor.timePart(value), Instant::from);
        } catch (DateTimeParseException e) {
            throw badRequest(BEFORE_FORMAT);
        }
        // Far-off years parse, but have no UTC day to start from: a 400, not a 500.
        if (at.isBefore(EARLIEST) || at.isAfter(LATEST)) throw badRequest(BEFORE_FORMAT);
        return new PageCursor(at, id);
    }

    private static void requireActorId(String id) {
        if (!ACTOR_ID.matcher(id).matches()) throw badRequest("actor id must be a Wikidata id, e.g. Q36301");
    }

    private static int intParam(String name, String value, int dflt, int min, int max) {
        if (value == null) return dflt;
        try {
            int n = Integer.parseInt(value);
            if (n >= min && n <= max) return n;
        } catch (NumberFormatException ignored) {
            // fall through to the 400
        }
        throw badRequest(name + " must be a whole number from " + min + " to " + max);
    }

    private static ApiException badRequest(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, message);
    }
}
