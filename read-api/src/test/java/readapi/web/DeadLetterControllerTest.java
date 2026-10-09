package readapi.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import readapi.domain.model.DeadLetter;
import readapi.domain.port.InMemoryActorReadStore;
import readapi.domain.port.InMemoryDeadLetterReader;
import readapi.domain.port.InMemoryPhotoSource;
import readapi.infrastructure.config.DomainConfig;

import java.time.Instant;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GET /api/dead-letters and the dead letters page (ADR-0044), served only on the operator
 * port (ADR-0059). Requests say which port they arrived on: {@link #OPERATOR} or {@link #PUBLIC}.
 */
@WebMvcTest
@Import(DomainConfig.class)
class DeadLetterControllerTest {

    /** The default ops.port. */
    private static final RequestPostProcessor OPERATOR = port(8082);
    private static final RequestPostProcessor PUBLIC = port(8080);

    private static RequestPostProcessor port(int port) {
        return request -> {
            request.setLocalPort(port);
            return request;
        };
    }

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
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    InMemoryDeadLetterReader reader;

    @BeforeEach
    void data() {
        reader.letters.clear();
        reader.unavailable = false;
        reader.busy = false;
        reader.letters.add(new DeadLetter("NewsTopic", 1, 41, "abc", "{not json", "org.json.JSONException",
                "A JSONObject text must begin with '{'", "org.json.JSONException: ...", "NewsMatcher",
                Instant.parse("2026-10-05T08:00:00Z")));
        reader.letters.add(new DeadLetter("ActorTopic", 0, 7, "Q1", null, "java.lang.NullPointerException", null,
                "java.lang.NullPointerException", "ActorConsumer", Instant.parse("2026-10-04T08:00:00Z")));
    }

    @Test
    void listsTheNewestFirstWithTheOriginalRecordAndWhy() throws Exception {
        mvc.perform(get("/api/dead-letters").with(OPERATOR))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retained").value(2))
                .andExpect(jsonPath("$.count").value(2))
                .andExpect(jsonPath("$.deadLetters[0].originalTopic").value("NewsTopic"))
                .andExpect(jsonPath("$.deadLetters[0].originalOffset").value(41))
                .andExpect(jsonPath("$.deadLetters[0].originalValue").value("{not json"))
                .andExpect(jsonPath("$.deadLetters[0].exceptionClass").value("org.json.JSONException"))
                .andExpect(jsonPath("$.deadLetters[0].failedAt").value("2026-10-05T08:00:00Z"))
                .andExpect(jsonPath("$.deadLetters[1].originalValue").value((Object) null));
    }

    @Test
    void filtersByTopic() throws Exception {
        mvc.perform(get("/api/dead-letters").param("topic", "ActorTopic").with(OPERATOR))
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.deadLetters[0].consumerApp").value("ActorConsumer"));
    }

    @Test
    void badParametersAre400() throws Exception {
        mvc.perform(get("/api/dead-letters").param("topic", "DeadLetterTopic").with(OPERATOR))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(containsString("ActorTopic or NewsTopic")));
        mvc.perform(get("/api/dead-letters").param("limit", "0").with(OPERATOR)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/dead-letters").param("limit", "many").with(OPERATOR)).andExpect(status().isBadRequest());
    }

    @Test
    void kafkaDownIs503WithAMessage() throws Exception {
        reader.unavailable = true;
        mvc.perform(get("/api/dead-letters").with(OPERATOR))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value(containsString("Kafka unavailable")));
    }

    @Test
    void tooManyReadsIs503WithRetryAfter() throws Exception {
        reader.busy = true;
        mvc.perform(get("/api/dead-letters").with(OPERATOR))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "5"))
                .andExpect(jsonPath("$.error").value(containsString("try again")));
    }

    @Test
    void readOnly() throws Exception {
        mvc.perform(post("/api/dead-letters").with(OPERATOR)).andExpect(status().isMethodNotAllowed());
    }

    @Test
    void thePageIsServedAndNeverInjectsRecordText() throws Exception {
        mvc.perform(get("/dead-letters.html").with(OPERATOR))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("<title>Dead Letters &middot; Newsreel</title>")))
                // The CSP allows no inline code: CSS and JS must stay in their files.
                .andExpect(content().string(not(containsString("<style"))))
                .andExpect(content().string(not(containsString("<script>"))))
                .andExpect(content().string(not(containsString(" style="))));
        mvc.perform(get("/dead-letters.js").with(OPERATOR))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("DeadLetterReplayer")))
                .andExpect(content().string(not(containsString(".innerHTML"))));
        mvc.perform(get("/dead-letters.css").with(OPERATOR)).andExpect(status().isOk());
    }

    @Test
    void onThePublicPortTheyDoNotExist() throws Exception {
        // ADR-0059: the same 404 as any unknown path, and nothing is read from Kafka.
        reader.lastMax = 0;
        for (String path : new String[]{"/api/dead-letters", "/api/dead-letters?topic=NewsTopic",
                "/dead-letters.html", "/dead-letters.js", "/dead-letters.css"}) {
            mvc.perform(get(path).with(PUBLIC))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error").value(containsString("No such endpoint")));
        }
        if (reader.lastMax != 0) throw new AssertionError("the public port read dead letters");
        // The public home page no longer links to them.
        mvc.perform(get("/index.html").with(PUBLIC))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("dead-letters"))));
    }

    @Test
    void theOperatorPortStillServesTheSite() throws Exception {
        // Its pages share the site's assets, so everything stays reachable there.
        mvc.perform(get("/index.html").with(OPERATOR)).andExpect(status().isOk());
        mvc.perform(get("/api/born-today").with(OPERATOR)).andExpect(status().isOk());
    }
}
