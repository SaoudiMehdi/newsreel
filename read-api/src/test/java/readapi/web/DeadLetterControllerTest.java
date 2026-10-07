package readapi.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import readapi.domain.model.DeadLetter;
import readapi.domain.port.InMemoryActorReadStore;
import readapi.domain.port.InMemoryDeadLetterReader;
import readapi.infrastructure.config.DomainConfig;

import java.time.Instant;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** GET /api/dead-letters and the dead letters page (ADR-0044). */
@WebMvcTest
@Import(DomainConfig.class)
class DeadLetterControllerTest {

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
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    InMemoryDeadLetterReader reader;

    @BeforeEach
    void data() {
        reader.letters.clear();
        reader.unavailable = false;
        reader.letters.add(new DeadLetter("NewsTopic", 1, 41, "abc", "{not json", "org.json.JSONException",
                "A JSONObject text must begin with '{'", "org.json.JSONException: ...", "NewsMatcher",
                Instant.parse("2026-10-05T08:00:00Z")));
        reader.letters.add(new DeadLetter("ActorTopic", 0, 7, "Q1", null, "java.lang.NullPointerException", null,
                "java.lang.NullPointerException", "ActorConsumer", Instant.parse("2026-10-04T08:00:00Z")));
    }

    @Test
    void listsTheNewestFirstWithTheOriginalRecordAndWhy() throws Exception {
        mvc.perform(get("/api/dead-letters"))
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
        mvc.perform(get("/api/dead-letters").param("topic", "ActorTopic"))
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.deadLetters[0].consumerApp").value("ActorConsumer"));
    }

    @Test
    void badParametersAre400() throws Exception {
        mvc.perform(get("/api/dead-letters").param("topic", "DeadLetterTopic")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(containsString("ActorTopic or NewsTopic")));
        mvc.perform(get("/api/dead-letters").param("limit", "0")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/dead-letters").param("limit", "many")).andExpect(status().isBadRequest());
    }

    @Test
    void kafkaDownIs503WithAMessage() throws Exception {
        reader.unavailable = true;
        mvc.perform(get("/api/dead-letters"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value(containsString("Kafka unavailable")));
    }

    @Test
    void readOnly() throws Exception {
        mvc.perform(post("/api/dead-letters")).andExpect(status().isMethodNotAllowed());
    }

    @Test
    void thePageIsServedAndNeverInjectsRecordText() throws Exception {
        mvc.perform(get("/dead-letters.html"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("<title>Dead Letters &middot; Newsreel</title>")))
                // The CSP allows no inline code: CSS and JS must stay in their files.
                .andExpect(content().string(not(containsString("<style"))))
                .andExpect(content().string(not(containsString("<script>"))))
                .andExpect(content().string(not(containsString(" style="))));
        mvc.perform(get("/dead-letters.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("DeadLetterReplayer")))
                .andExpect(content().string(not(containsString(".innerHTML"))));
        mvc.perform(get("/dead-letters.css")).andExpect(status().isOk());
        mvc.perform(get("/index.html"))
                .andExpect(content().string(containsString("href=\"/dead-letters.html\"")));
    }
}
