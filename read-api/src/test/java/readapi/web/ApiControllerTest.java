package readapi.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.web.servlet.MockMvc;
import readapi.domain.SampleData;
import readapi.domain.port.InMemoryActorReadStore;
import readapi.domain.port.InMemoryDeadLetterReader;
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
                .andExpect(jsonPath("$.photo.source").value("https://commons.wikimedia.org/wiki/File:Anne_Hathaway_2023.jpg"));
        mvc.perform(get("/api/actors/Q100000003"))   // a profile without a photo
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.photo").value((Object) null));
    }

    @Test
    void thePhotoIsServedWithAWeekOfCaching() throws Exception {
        mvc.perform(get("/api/actors/" + SampleData.HATHAWAY + "/photo"))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/png"))
                .andExpect(content().bytes(InMemoryPhotoSource.PNG))
                .andExpect(header().string("Cache-Control", "max-age=604800, public"))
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
                .andExpect(jsonPath("$.actors[0].photo").value(annePhoto));
        mvc.perform(get("/api/trending"))
                .andExpect(jsonPath("$.actors[?(@.idActor == '" + SampleData.HATHAWAY + "')].photo").value(annePhoto))
                .andExpect(jsonPath("$.actors[?(@.idActor == 'Q777')].photo").value((Object) null));
        mvc.perform(get("/api/actors/Q777/related"))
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
    void thePageIsServedAndNeverInjectsFeedText() throws Exception {
        mvc.perform(get("/")).andExpect(forwardedUrl("index.html"));
        mvc.perform(get("/index.html"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy", ResponseHeadersFilter.CONTENT_SECURITY_POLICY))
                .andExpect(content().string(containsString("<title>Born Today &middot; Newsreel</title>")))
                // The CSP allows no inline code: CSS and JS must stay in their files.
                .andExpect(content().string(not(containsString("<style"))))
                .andExpect(content().string(not(containsString("<script>"))))
                .andExpect(content().string(not(containsString(" style="))));
        mvc.perform(get("/site.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("textContent")))
                .andExpect(content().string(not(containsString(".innerHTML"))));
        mvc.perform(get("/site.css")).andExpect(status().isOk());
    }

    @Test
    void thePrivacyPageIsServedAndLinked() throws Exception {
        mvc.perform(get("/privacy.html"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy", ResponseHeadersFilter.CONTENT_SECURITY_POLICY))
                .andExpect(content().string(containsString("<title>Privacy &middot; Newsreel</title>")))
                .andExpect(content().string(containsString("no cookies")))
                .andExpect(content().string(not(containsString("<style"))))
                .andExpect(content().string(not(containsString("<script>"))))
                .andExpect(content().string(not(containsString(" style="))));
        mvc.perform(get("/index.html")).andExpect(content().string(containsString("href=\"/privacy\"")));
    }

    @Test
    void everyPageKeepsItsCodeInFilesAndNeverInjectsHtml() throws Exception {
        // The strict CSP blocks inline code, so a page that sneaks some in breaks silently in browsers.
        // Checked on the operator port (ADR-0059), the one that serves every page, dead letters included.
        org.springframework.test.web.servlet.request.RequestPostProcessor operatorPort = r -> { r.setLocalPort(8082); return r; };
        for (String page : new String[]{"index", "news", "actor", "week", "on-this-day", "about", "privacy", "dead-letters", "404"}) {
            mvc.perform(get("/" + page + ".html").with(operatorPort))
                    .andExpect(status().isOk())
                    .andExpect(content().string(not(containsString("<style"))))
                    .andExpect(content().string(not(containsString("<script>"))))
                    .andExpect(content().string(not(containsString(" style="))))
                    .andExpect(content().string(not(org.hamcrest.Matchers.matchesPattern("(?s).*\\son[a-z]+=.*"))));
        }
        for (String script : new String[]{"site", "index", "news", "actor", "week", "on-this-day", "about", "dead-letters"}) {
            mvc.perform(get("/" + script + ".js").with(operatorPort))
                    .andExpect(status().isOk())
                    .andExpect(content().string(not(containsString(".innerHTML"))));
        }
    }

    @Test
    void aMissingPageIsTheSites404PageForBrowsersAndJsonOtherwise() throws Exception {
        mvc.perform(get("/no-such-page").accept(org.springframework.http.MediaType.TEXT_HTML))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith("text/html"))
                .andExpect(content().string(containsString("Page not found")));
        mvc.perform(get("/no-such-page"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value(containsString("No such endpoint")));
        // The API stays JSON, even for a browser.
        mvc.perform(get("/api/no-such-endpoint").accept(org.springframework.http.MediaType.TEXT_HTML))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith("application/json"));
    }

    @Test
    void faviconRobotsAndAPrivacyPageWithoutTheRepoLink() throws Exception {
        mvc.perform(get("/favicon.svg")).andExpect(status().isOk())
                .andExpect(content().string(containsString("<svg")));
        mvc.perform(get("/favicon.ico")).andExpect(forwardedUrl("/favicon.svg"));
        mvc.perform(get("/robots.txt")).andExpect(status().isOk())
                .andExpect(content().string(containsString("Disallow: /api/")));
        // The repository is private: the page must not send readers there.
        mvc.perform(get("/privacy.html")).andExpect(content().string(not(containsString("github.com"))));
    }

    @Test
    void pagesHaveCleanUrls() throws Exception {
        mvc.perform(get("/actors/" + SampleData.HATHAWAY)).andExpect(forwardedUrl("/actor.html"));
        mvc.perform(get("/news")).andExpect(forwardedUrl("/news.html"));
        mvc.perform(get("/week")).andExpect(forwardedUrl("/week.html"));
        mvc.perform(get("/on-this-day")).andExpect(forwardedUrl("/on-this-day.html"));
        mvc.perform(get("/about")).andExpect(forwardedUrl("/about.html"));
        mvc.perform(get("/privacy")).andExpect(forwardedUrl("/privacy.html"));
        // Only Wikidata ids have an actor page.
        mvc.perform(get("/actors/nm0004266")).andExpect(status().isNotFound());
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
                // An actor the index doesn't know keeps its id, with no name.
                .andExpect(jsonPath("$.news[0].actors[1].idActor").value("Q777"))
                .andExpect(jsonPath("$.news[0].actors[1].name").isEmpty())
                .andExpect(jsonPath("$.next").isEmpty());
        mvc.perform(get("/api/news").param("before", "2026-10-04T10:00:00Z")).andExpect(jsonPath("$.count").value(0));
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
                .andExpect(jsonPath("$.actors[0].headline.source").value("deadline.com"))
                .andExpect(jsonPath("$.actors[0].headline.publishedAt").value("2026-10-04T10:00:00Z"))
                .andExpect(jsonPath("$.actors[1].headline.newsId").value(SampleData.ARTICLE));
    }

    @Test
    void relatedActorsComeFromTheSameArticles() throws Exception {
        // The sample article names Anne Hathaway and Q777, an actor not in the index.
        mvc.perform(get("/api/actors/" + SampleData.HATHAWAY + "/related"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idActor").value(SampleData.HATHAWAY))
                .andExpect(jsonPath("$.days").value(30))
                .andExpect(jsonPath("$.actors[0].idActor").value("Q777"))
                .andExpect(jsonPath("$.actors[0].name").value((Object) null))
                .andExpect(jsonPath("$.actors[0].together").value(1));
        mvc.perform(get("/api/actors/Q777/related"))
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
