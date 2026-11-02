package readapi.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import readapi.domain.SampleData;
import readapi.domain.port.InMemoryActorReadStore;
import readapi.domain.port.InMemoryDeadLetterReader;
import readapi.domain.port.InMemoryPageviewSource;
import readapi.domain.port.InMemoryPhotoSource;
import readapi.domain.service.ActorSearchService;
import readapi.infrastructure.config.DomainConfig;

import java.time.Clock;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The HTTP layer: parameters, JSON shape, status codes, headers and the page. The domain
 * services are real, on an in-memory store; their rules are tested in domain/service.
 */
@WebMvcTest
@Import(DomainConfig.class)
// The sample news is from variety.com, headline-only by default (ADR-0081): let its summaries through
@TestPropertySource(properties = "news.headlineOnlySources=etonline.com")
class ApiControllerTest {

    @TestConfiguration
    static class Config {
        @Bean
        InMemoryActorReadStore store() {
            return new InMemoryActorReadStore();
        }

        @Bean
        InMemoryDeadLetterReader deadLetterReader() {
            return new InMemoryDeadLetterReader();
        }

        @Bean
        InMemoryPageviewSource pageviewSource() {
            return new InMemoryPageviewSource();
        }

        @Bean
        InMemoryPhotoSource photoSource() {
            return new InMemoryPhotoSource().with("Anne Hathaway 2023.jpg");
        }

        /** Replaces the system clock: today is 2026-10-04 (UTC). */
        @Bean
        @Primary
        Clock fixedClock() {
            return SampleData.TODAY;
        }
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    InMemoryActorReadStore store;
    @Autowired
    ActorSearchService search;
    @Autowired
    InMemoryPhotoSource photoSource;
    @Autowired
    InMemoryPageviewSource pageviews;
    @Autowired
    readapi.domain.service.MostReadService mostRead;

    @BeforeEach
    void data() {
        SampleData.load(store);
        search.refresh();
    }

    @Test
    void aProfileCarriesItsPhotoCredit() throws Exception {
        // ADR-0065: the photo is served here, and its credit comes with the profile.
        mvc.perform(get("/api/actors/" + SampleData.HATHAWAY))
                .andExpect(jsonPath("$.photo.url").value("/api/actors/" + SampleData.HATHAWAY + "/photo"))
                .andExpect(jsonPath("$.photo.author").value("Jane Photographer"))
                .andExpect(jsonPath("$.photo.licence").value("CC BY-SA 4.0"))
                .andExpect(jsonPath("$.photo.licenceUrl").value("https://creativecommons.org/licenses/by-sa/4.0"))
                .andExpect(jsonPath("$.photo.source").value("https://commons.wikimedia.org/wiki/File:Anne_Hathaway_2023.jpg"))
                .andExpect(jsonPath("$.photo.attribution").value((Object) null))
                // ADR-0080: what they're known for, and their awards, best known first
                .andExpect(jsonPath("$.knownFor[0].title").value("Interstellar"))
                .andExpect(jsonPath("$.knownFor[0].year").value(2014))
                .andExpect(jsonPath("$.knownFor[1].year").value((Object) null))
                .andExpect(jsonPath("$.awards[0].label").value("Academy Award for Best Supporting Actress"))
                .andExpect(jsonPath("$.photo.personalityRights").value(false));
        mvc.perform(get("/api/actors/Q100000003"))   // a profile without a photo
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.photo").value((Object) null));
    }

    @Test
    void everyActorIdForTheSitemap() throws Exception {
        // ADR-0073: one page holds every sample actor; "ids" isn't taken for an actor id.
        mvc.perform(get("/api/actors/ids"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.pages").value(1))
                .andExpect(jsonPath("$.total").value(search.size()))
                .andExpect(jsonPath("$.ids.length()").value(search.size()))
                .andExpect(jsonPath("$.ids[0]").value(SampleData.HATHAWAY))
                .andExpect(jsonPath("$.asOf").isNotEmpty());
        mvc.perform(get("/api/actors/ids").param("page", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ids.length()").value(0));
        for (String bad : new String[]{"-1", "x", "1.5"}) {
            mvc.perform(get("/api/actors/ids").param("page", bad))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value(containsString("page")));
        }
    }

    @Test
    void activityIsStoriesPerDayOldestFirst() throws Exception {
        // ADR-0077: 30 days by default, today last
        mvc.perform(get("/api/actors/" + SampleData.HATHAWAY + "/activity"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idActor").value(SampleData.HATHAWAY))
                .andExpect(jsonPath("$.days").value(30))
                .andExpect(jsonPath("$.from").value("2026-09-05"))
                .andExpect(jsonPath("$.to").value("2026-10-04"))
                .andExpect(jsonPath("$.perDay.length()").value(30))
                .andExpect(jsonPath("$.total").isNumber());
        mvc.perform(get("/api/actors/" + SampleData.HATHAWAY + "/activity").param("days", "7"))
                .andExpect(jsonPath("$.perDay.length()").value(7));
        for (String bad : new String[]{"0", "91", "x"}) {
            mvc.perform(get("/api/actors/" + SampleData.HATHAWAY + "/activity").param("days", bad))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value(containsString("days")));
        }
        mvc.perform(get("/api/actors/abc/activity")).andExpect(status().isBadRequest());
    }

    @Test
    void mostReadOnWikipediaNamesListedActors() throws Exception {
        // ADR-0080: yesterday's most-read articles about actors in the index
        pageviews.top.put(java.time.LocalDate.parse("2026-10-03"), java.util.List.of(
                new readapi.domain.port.PageviewSource.TopArticle("Anne_Hathaway", 250_000),
                new readapi.domain.port.PageviewSource.TopArticle("Someone_Else", 100_000)));
        pageviews.ids.put("Anne_Hathaway", SampleData.HATHAWAY);
        pageviews.ids.put("Someone_Else", "Q999999");
        mvc.perform(get("/api/most-read"))
                .andExpect(jsonPath("$.actors.length()").value(0));   // before the first refresh
        mostRead.refresh();   // the scheduler's job (MostReadRefresher)
        mvc.perform(get("/api/most-read"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.day").value("2026-10-03"))
                .andExpect(jsonPath("$.actors.length()").value(1))
                .andExpect(jsonPath("$.actors[0].name").value("Anne Hathaway"))
                .andExpect(jsonPath("$.actors[0].views").value(250000));
        mvc.perform(get("/api/most-read").param("limit", "21")).andExpect(status().isBadRequest());
    }

    @Test
    void thePhotoIsServedWithADayOfCaching() throws Exception {
        mvc.perform(get("/api/actors/" + SampleData.HATHAWAY + "/photo"))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/png"))
                .andExpect(content().bytes(InMemoryPhotoSource.PNG))
                .andExpect(header().string("Cache-Control", "max-age=86400, public"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));
        mvc.perform(get("/api/actors/Q100000003/photo"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("No photo for Q100000003"));
        mvc.perform(get("/api/actors/Q404404/photo")).andExpect(status().isNotFound());
        mvc.perform(get("/api/actors/abc/photo")).andExpect(status().isBadRequest());
    }

    @Test
    void aCommonsOutageIsA503ForThePhotoButNotForTheProfile() throws Exception {
        // Its own file: the service remembers the failure for a few minutes.
        store.actors.put("Q100000009", new readapi.domain.model.Actor("Q100000009", "Down Photo", null, null, 5, null, null,
                null, "Down.jpg"));
        photoSource.with("Down.jpg").unavailable = true;
        try {
            mvc.perform(get("/api/actors/Q100000009"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.photo").value((Object) null));
            mvc.perform(get("/api/actors/Q100000009/photo"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Retry-After", "60"));
            photoSource.unavailable = false;
            photoSource.busy = true;
            store.actors.put("Q100000010", new readapi.domain.model.Actor("Q100000010", "Busy Photo", null, null, 5, null,
                    null, null, "Busy.jpg"));
            // ADR-0069: while busy, the profile still answers, without the photo.
            mvc.perform(get("/api/actors/Q100000010"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.photo").value((Object) null));
            mvc.perform(get("/api/actors/Q100000010/photo"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Retry-After", "5"));
        } finally {
            photoSource.unavailable = false;
            photoSource.busy = false;
        }
    }

    @Test
    void listsSayWhichActorsHaveAPhoto() throws Exception {
        // ADR-0067: the photo's URL when the actor has a Commons file, null otherwise.
        String annePhoto = "/api/actors/" + SampleData.HATHAWAY + "/photo";
        mvc.perform(get("/api/birthdays").param("from", "11-12").param("days", "1"))
                .andExpect(jsonPath("$.byDay[0].actors[?(@.idActor == '" + SampleData.HATHAWAY + "')].photo").value(annePhoto))
                .andExpect(jsonPath("$.byDay[0].actors[?(@.idActor == '" + SampleData.NOBODY + "')].photo").value((Object) null));
        mvc.perform(get("/api/search").param("q", "Anne"))
                .andExpect(jsonPath("$.actors[0].photo").value(annePhoto))
                .andExpect(jsonPath("$.actors[0].knownFor[0].title").value("Interstellar"));
        mvc.perform(get("/api/trending"))
                .andExpect(jsonPath("$.actors[?(@.idActor == '" + SampleData.HATHAWAY + "')].photo").value(annePhoto))
                .andExpect(jsonPath("$.actors[?(@.idActor == '" + SampleData.NOBODY + "')].photo").value((Object) null));
        mvc.perform(get("/api/actors/" + SampleData.NOBODY + "/related"))
                .andExpect(jsonPath("$.actors[0].photo").value(annePhoto));
        // ADR-0070: and the actors named in each article of the feed.
        mvc.perform(get("/api/news"))
                .andExpect(jsonPath("$.news[0].actors[0].photo").value(annePhoto))
                .andExpect(jsonPath("$.news[0].actors[1].photo").value((Object) null));
    }

    @Test
    void errorsAreJsonWhateverTheClientAccepts() throws Exception {
        // ADR-0067: an image request without a photo, or an HTML-only client on an API, used to
        // turn the error itself into a 500.
        mvc.perform(get("/api/actors/Q100000003/photo").header("Accept", "image/avif,image/webp,image/png"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.error").value("No photo for Q100000003"));
        mvc.perform(get("/api/news").header("Accept", "text/html"))
                .andExpect(status().isNotAcceptable())
                .andExpect(jsonPath("$.error").value("This endpoint answers in JSON"));
        mvc.perform(get("/api/actors/abc").header("Accept", "image/png"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith("application/json"));
    }

    @Test
    void bornTodayIsTypedJson() throws Exception {
        mvc.perform(get("/api/born-today"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.date").value("10-04"))
                .andExpect(jsonPath("$.bornThatDay").value(1))
                .andExpect(jsonPath("$.actors[0].birthDate").value("1900-10-04"))
                .andExpect(jsonPath("$.actors[0].deathDate").value("1950-10-03"))
                .andExpect(jsonPath("$.actors[0].age").value(49))
                .andExpect(jsonPath("$.actors[0].sitelinks").value(50));
        mvc.perform(get("/api/born-today").param("date", "11-12").param("newsPerActor", "2"))
                .andExpect(jsonPath("$.actors[0].news[0].role").value("subject"))
                .andExpect(jsonPath("$.actors[0].news[0].publishedAt").value("2026-10-03T10:00:00Z"))
                .andExpect(jsonPath("$.actors[1].deathDate").value((Object) null));
    }

    @Test
    void parametersReachTheService() throws Exception {
        mvc.perform(get("/api/born-today").param("date", "11-12").param("inNews", "true"))
                .andExpect(jsonPath("$.count").value(1));
    }

    @Test
    void actorAndArticle() throws Exception {
        mvc.perform(get("/api/actors/" + SampleData.HATHAWAY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.age").value(43))
                .andExpect(jsonPath("$.idActor").value("Q36301"))
                .andExpect(jsonPath("$.imdbId").value("nm0004266"))
                .andExpect(jsonPath("$.tmdbId").value((Object) null))
                .andExpect(jsonPath("$.description").value("American actress (born 1982)"));
        // An actor without one has a null description, never a missing field.
        mvc.perform(get("/api/actors/Q100000003")).andExpect(jsonPath("$.description").value((Object) null));
        mvc.perform(get("/api/news/" + SampleData.ARTICLE)).andExpect(jsonPath("$.source").value("deadline.com"));
    }

    @Test
    void actorNewsPagesWithTheNextCursor() throws Exception {
        mvc.perform(get("/api/actors/" + SampleData.HATHAWAY + "/news").param("limit", "2"))
                .andExpect(jsonPath("$.count").value(2))
                // ADR-0061: a standfirst when the article has one, null otherwise.
                .andExpect(jsonPath("$.news[0].summary").value((Object) null))
                .andExpect(jsonPath("$.news[1].summary").value("Anne Hathaway signs on to a new film."))
                // ADR-0056: the cursor is the last row's time and news id.
                .andExpect(jsonPath("$.next").value("2026-10-03T10:00:00Z~" + SampleData.newsId("3")));
        mvc.perform(get("/api/actors/" + SampleData.HATHAWAY + "/news").param("limit", "2")
                        .param("before", "2026-10-03T10:00:00Z~" + SampleData.newsId("3")))
                .andExpect(jsonPath("$.news[0].title").value("Title 2"));
        mvc.perform(get("/api/actors/" + SampleData.HATHAWAY + "/news").param("limit", "2")
                        .param("before", "2026-10-03T10:00:00Z"))   // a bare time still works
                .andExpect(jsonPath("$.news[0].title").value("Title 2"));
        mvc.perform(get("/api/actors/" + SampleData.HATHAWAY + "/news").param("role", "subject"))
                .andExpect(jsonPath("$.count").value(2))
                .andExpect(jsonPath("$.next").value((Object) null));
    }

    @Test
    void badInputIs400WithAMessage() throws Exception {
        mvc.perform(get("/api/born-today").param("date", "13-01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(containsString("MM-DD")));
        mvc.perform(get("/api/born-today").param("date", "02-30"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(containsString("real day")));
        mvc.perform(get("/api/born-today").param("limit", "0")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/actors/robert")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/actors/nm0004266")).andExpect(status().isBadRequest()) // IMDb ids are no longer actor ids
                .andExpect(jsonPath("$.error").value("actor id must be a Wikidata id, e.g. Q36301"));
        mvc.perform(get("/api/actors/" + SampleData.HATHAWAY + "/news").param("role", "star")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/actors/" + SampleData.HATHAWAY + "/news").param("before", "yesterday")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/news/xyz")).andExpect(status().isBadRequest());
    }

    @Test
    void missingIs404AndOnlyGetIsAllowed() throws Exception {
        mvc.perform(get("/api/actors/Q999999999")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("No actor Q999999999"));
        mvc.perform(get("/api/news/" + "b".repeat(64))).andExpect(status().isNotFound());
        mvc.perform(get("/api/nothing")).andExpect(status().isNotFound()).andExpect(jsonPath("$.error").exists());
        mvc.perform(post("/api/born-today")).andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.error").value("Only GET is supported"));
    }

    @Test
    void responseHeaders() throws Exception {
        mvc.perform(get("/api/born-today"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Content-Security-Policy", ResponseHeadersFilter.CONTENT_SECURITY_POLICY))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().exists("Permissions-Policy"));
    }

    @Test
    void theCspAllowsNothingInlineOrForeign() {
        String csp = ResponseHeadersFilter.CONTENT_SECURITY_POLICY;
        assertFalse(csp.contains("unsafe-inline") || csp.contains("unsafe-eval") || csp.contains("*"), csp);
        assertTrue(csp.contains("frame-ancestors 'none'"), csp);
    }

    @Test
    void theOldPagesAreGoneAndEveryMissingPathIsJson() throws Exception {
        // ADR-0072: the website is newsreel-web; the read API serves no public page, and its
        // 404 is JSON even for a browser.
        for (String path : new String[]{"/", "/index.html", "/news", "/week", "/on-this-day", "/about", "/privacy",
                "/actors/" + SampleData.HATHAWAY, "/site.css", "/site.js", "/robots.txt", "/no-such-page"}) {
            mvc.perform(get(path).accept(org.springframework.http.MediaType.TEXT_HTML))
                    .andExpect(status().isNotFound())
                    .andExpect(content().contentTypeCompatibleWith("application/json"))
                    .andExpect(jsonPath("$.error").value(containsString("No such endpoint")));
        }
        mvc.perform(get("/api/no-such-endpoint"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith("application/json"));
    }

    @Test
    void theOperatorPageKeepsItsCodeInFilesAndNeverInjectsHtml() throws Exception {
        // The strict CSP blocks inline code, so a page that sneaks some in breaks silently in browsers.
        // Checked on the operator port (ADR-0059), the only one that serves it.
        org.springframework.test.web.servlet.request.RequestPostProcessor operatorPort = r -> { r.setLocalPort(8082); return r; };
        mvc.perform(get("/dead-letters.html").with(operatorPort))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy", ResponseHeadersFilter.CONTENT_SECURITY_POLICY))
                .andExpect(content().string(not(containsString("<style"))))
                .andExpect(content().string(not(containsString("<script>"))))
                .andExpect(content().string(not(containsString(" style="))))
                .andExpect(content().string(not(org.hamcrest.Matchers.matchesPattern("(?s).*\\son[a-z]+=.*"))));
        mvc.perform(get("/dead-letters.js").with(operatorPort))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString(".innerHTML"))));
    }

    @Test
    void theFaviconStaysForTheOperatorPage() throws Exception {
        mvc.perform(get("/favicon.svg")).andExpect(status().isOk())
                .andExpect(content().string(containsString("<svg")));
        mvc.perform(get("/favicon.ico")).andExpect(forwardedUrl("/favicon.svg"));
    }

    @Test
    void searchFindsActorsByNamePrefixMostNotableFirst() throws Exception {
        mvc.perform(get("/api/search").param("q", "hath"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.query").value("hath"))
                .andExpect(jsonPath("$.approximate").value(false))
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.actors[0].idActor").value(SampleData.HATHAWAY))
                .andExpect(jsonPath("$.actors[0].name").value("Anne Hathaway"))
                .andExpect(jsonPath("$.actors[0].description").value("American actress (born 1982)"));
        mvc.perform(get("/api/born-today").param("date", "11-12"))
                .andExpect(jsonPath("$.actors[0].description").value("American actress (born 1982)"));
        mvc.perform(get("/api/trending"))
                .andExpect(jsonPath("$.actors[0].description").value("American actress (born 1982)"));
        mvc.perform(get("/api/search").param("q", "zzz")).andExpect(jsonPath("$.count").value(0));
        mvc.perform(get("/api/search").param("q", "hathway"))
                .andExpect(jsonPath("$.approximate").value(true))
                .andExpect(jsonPath("$.actors[0].idActor").value(SampleData.HATHAWAY));
    }

    @Test
    void searchRejectsTooShortOrTooLongQueries() throws Exception {
        mvc.perform(get("/api/search")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/search").param("q", "a")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("q must be 2 to 60 characters"));
        mvc.perform(get("/api/search").param("q", "x".repeat(61))).andExpect(status().isBadRequest());
        mvc.perform(get("/api/search").param("q", "anne").param("limit", "99")).andExpect(status().isBadRequest());
    }

    @Test
    void birthdaysListConsecutiveDays() throws Exception {
        mvc.perform(get("/api/birthdays"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.from").value("10-04"))
                .andExpect(jsonPath("$.byDay.length()").value(7))
                .andExpect(jsonPath("$.byDay[0].actors[0].idActor").value(SampleData.OLD_STAR))
                .andExpect(jsonPath("$.byDay[6].date").value("10-10"));
        mvc.perform(get("/api/birthdays").param("from", "11-11").param("days", "2"))
                .andExpect(jsonPath("$.byDay[1].bornThatDay").value(2));
        mvc.perform(get("/api/birthdays").param("days", "0")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/birthdays").param("from", "13-01")).andExpect(status().isBadRequest());
    }

    @Test
    void onThisDayListsWhoDiedThatDay() throws Exception {
        // Old Star died on 1950-10-03; nobody in the sample died on today's date (10-04).
        mvc.perform(get("/api/on-this-day"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.date").value("10-04"))
                .andExpect(jsonPath("$.diedThatDay").value(0))
                .andExpect(jsonPath("$.actors").isEmpty());
        mvc.perform(get("/api/on-this-day").param("date", "10-03"))
                .andExpect(jsonPath("$.diedThatDay").value(1))
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.actors[0].idActor").value(SampleData.OLD_STAR))
                .andExpect(jsonPath("$.actors[0].name").value("Old Star"))
                .andExpect(jsonPath("$.actors[0].birthDate").value("1900-10-04"))
                .andExpect(jsonPath("$.actors[0].deathDate").value("1950-10-03"))
                .andExpect(jsonPath("$.actors[0].ageAtDeath").value(49))
                .andExpect(jsonPath("$.actors[0].yearsAgo").value(76))
                .andExpect(jsonPath("$.actors[0].sitelinks").value(50));
        mvc.perform(get("/api/on-this-day").param("date", "02-30")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/on-this-day").param("date", "1003")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/on-this-day").param("limit", "0")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/on-this-day").param("limit", "501")).andExpect(status().isBadRequest());
    }

    @Test
    void diedInAYear() throws Exception {
        mvc.perform(get("/api/died-in").param("year", "1950"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.year").value(1950))
                .andExpect(jsonPath("$.diedThatYear").value(1))
                .andExpect(jsonPath("$.actors[0].idActor").value(SampleData.OLD_STAR))
                .andExpect(jsonPath("$.actors[0].deathDate").value("1950-10-03"));
        mvc.perform(get("/api/died-in")).andExpect(status().isOk()).andExpect(jsonPath("$.year").value(2026));
        mvc.perform(get("/api/died-in").param("year", "abc")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/died-in").param("year", "1799")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/died-in").param("limit", "1001")).andExpect(status().isBadRequest());
    }

    @Test
    void statusReportsTheSearchIndex() throws Exception {
        mvc.perform(get("/api/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.actorsIndexed").value(4))
                .andExpect(jsonPath("$.actorsIndexedAt").exists())
                .andExpect(jsonPath("$.today").value("2026-10-04"));
    }

    @Test
    void theFeedNamesActorsFromTheIndex() throws Exception {
        mvc.perform(get("/api/news"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.news[0].title").value("Anne Hathaway joins a new film"))
                .andExpect(jsonPath("$.news[0].summary").value("The actress joins the cast of a new drama."))
                .andExpect(jsonPath("$.news[0].actors[0].idActor").value(SampleData.HATHAWAY))
                .andExpect(jsonPath("$.news[0].actors[0].name").value("Anne Hathaway"))
                .andExpect(jsonPath("$.news[0].actors[0].role").value("subject"))
                .andExpect(jsonPath("$.news[0].actors[1].idActor").value(SampleData.NOBODY))
                .andExpect(jsonPath("$.news[0].actors[1].name").value("No News"))
                .andExpect(jsonPath("$.news[0].actors[1].role").value("mentioned"))
                .andExpect(jsonPath("$.next").isEmpty());
        mvc.perform(get("/api/news").param("before", "2026-10-04T10:00:00Z")).andExpect(jsonPath("$.count").value(0));
    }

    @Test
    void aPastWeeksRanking() throws Exception {
        // Today is Sunday 4 October 2026 (week 40): week 39 is over, week 40 isn't.
        mvc.perform(get("/api/trending/week").param("week", "2026-W39"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.week").value("2026-W39"))
                .andExpect(jsonPath("$.from").value("2026-09-21"))
                .andExpect(jsonPath("$.to").value("2026-09-27"))
                .andExpect(jsonPath("$.actors").isArray());
        mvc.perform(get("/api/trending/week").param("week", "2026-W40")).andExpect(status().isNotFound());
        mvc.perform(get("/api/trending/week").param("week", "2026-W54")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/trending/week").param("week", "2026-44")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/trending/week")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/trending/week").param("week", "2026-W39").param("limit", "31"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void trendingRanksTheWeek() throws Exception {
        mvc.perform(get("/api/trending"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.days").value(7))
                .andExpect(jsonPath("$.actors[0].idActor").value(SampleData.HATHAWAY))
                .andExpect(jsonPath("$.actors[0].name").value("Anne Hathaway"))
                .andExpect(jsonPath("$.actors[0].about").value(1))
                // 2 hours old, no usual news: 2 x 0.5^(2/48) and 1 x 0.5^(2/48), to 2 decimals.
                .andExpect(jsonPath("$.actors[0].score").value(1.94))
                // ADR-0063: rank, movement (null: new to the list) and the 7-day sparkline, oldest first.
                .andExpect(jsonPath("$.actors[0].rank").value(1))
                .andExpect(jsonPath("$.actors[0].previousRank").value((Object) null))
                .andExpect(jsonPath("$.actors[0].daily.length()").value(7))
                .andExpect(jsonPath("$.actors[0].daily[6]").value(1))
                .andExpect(jsonPath("$.actors[1].score").value(0.97))
                // ADR-0070: the article behind the rank, for the "why trending" line.
                .andExpect(jsonPath("$.actors[0].headline.newsId").value(SampleData.ARTICLE))
                .andExpect(jsonPath("$.actors[0].headline.title").value("Anne Hathaway joins a new film"))
                .andExpect(jsonPath("$.actors[0].headline.link").isString())
                .andExpect(jsonPath("$.actors[0].headline.source").value("deadline.com"))
                .andExpect(jsonPath("$.actors[0].headline.publishedAt").value("2026-10-04T10:00:00Z"))
                // ADR-0079: only mentioned in the period: no headline, the description explains instead
                .andExpect(jsonPath("$.actors[1].headline").value((Object) null));
    }

    @Test
    void relatedActorsComeFromTheSameArticles() throws Exception {
        // The sample article names Anne Hathaway, and mentions "No News".
        mvc.perform(get("/api/actors/" + SampleData.HATHAWAY + "/related"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idActor").value(SampleData.HATHAWAY))
                .andExpect(jsonPath("$.days").value(30))
                .andExpect(jsonPath("$.actors[0].idActor").value(SampleData.NOBODY))
                .andExpect(jsonPath("$.actors[0].name").value("No News"))
                .andExpect(jsonPath("$.actors[0].together").value(1));
        mvc.perform(get("/api/actors/" + SampleData.NOBODY + "/related"))
                .andExpect(jsonPath("$.actors[0].name").value("Anne Hathaway"))
                .andExpect(jsonPath("$.actors[0].description").value("American actress (born 1982)"));
        mvc.perform(get("/api/actors/abc/related")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/actors/Q1/related").param("limit", "0")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/actors/Q1/related").param("limit", "21")).andExpect(status().isBadRequest());
    }

    @Test
    void feedAndTrendingValidateTheirParameters() throws Exception {
        mvc.perform(get("/api/news").param("limit", "0")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/news").param("limit", "51")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/news").param("before", "yesterday")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/news").param("before", "2026-10-04T10:00:00Z~not-a-news-id")).andExpect(status().isBadRequest());
        // A far-off year parses as an instant but has no UTC day: 400, not 500.
        mvc.perform(get("/api/news").param("before", "+1000000000-01-01T00:00:00Z")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/trending").param("days", "15")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/trending").param("limit", "0")).andExpect(status().isBadRequest());
    }
}
