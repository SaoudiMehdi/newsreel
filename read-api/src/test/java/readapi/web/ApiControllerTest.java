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

    @BeforeEach
    void data() {
        SampleData.load(store);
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
                .andExpect(jsonPath("$.tmdbId").value((Object) null));
        mvc.perform(get("/api/news/" + SampleData.ARTICLE)).andExpect(jsonPath("$.source").value("deadline.com"));
    }

    @Test
    void actorNewsPagesWithTheNextCursor() throws Exception {
        mvc.perform(get("/api/actors/" + SampleData.HATHAWAY + "/news").param("limit", "2"))
                .andExpect(jsonPath("$.count").value(2))
                .andExpect(jsonPath("$.next").value("2026-10-03T10:00:00Z"));
        mvc.perform(get("/api/actors/" + SampleData.HATHAWAY + "/news").param("limit", "2")
                        .param("before", "2026-10-03T10:00:00Z"))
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
        mvc.perform(get("/index.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("textContent")))
                .andExpect(content().string(not(containsString(".innerHTML"))));
        mvc.perform(get("/index.css")).andExpect(status().isOk());
    }

    @Test
    void thePrivacyPageIsServedAndLinked() throws Exception {
        mvc.perform(get("/privacy.html"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy", ResponseHeadersFilter.CONTENT_SECURITY_POLICY))
                .andExpect(content().string(containsString("<title>Privacy &middot; Newsreel</title>")))
                .andExpect(content().string(containsString("no cookies")))
                .andExpect(content().string(not(containsString("<style"))))
                .andExpect(content().string(not(containsString("<script"))))
                .andExpect(content().string(not(containsString(" style="))));
        mvc.perform(get("/index.html")).andExpect(content().string(containsString("href=\"/privacy.html\"")));
    }
}
