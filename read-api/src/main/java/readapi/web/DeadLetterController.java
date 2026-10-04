package readapi.web;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import readapi.domain.service.DeadLetterService;
import readapi.web.dto.Responses.DeadLettersResponse;

import java.util.Set;

/**
 * The newest dead letters (ADR-0044), for the dead letters page. Read-only: replaying is a
 * command (DeadLetterReplayer), shown on the page, never an HTTP call.
 */
@RestController
@RequestMapping("/api")
class DeadLetterController {

    /** The topics the pipeline's consumers read: the only ones a dead letter can come from. */
    private static final Set<String> SOURCE_TOPICS = Set.of("ActorTopic", "NewsTopic");

    private final DeadLetterService deadLetters;

    DeadLetterController(DeadLetterService deadLetters) {
        this.deadLetters = deadLetters;
    }

    @GetMapping("/dead-letters")
    DeadLettersResponse deadLetters(@RequestParam(required = false) String topic,
                                    @RequestParam(required = false) String limit) {
        if (topic != null && !SOURCE_TOPICS.contains(topic)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "topic must be ActorTopic or NewsTopic");
        }
        int max = 50;
        if (limit != null) {
            try {
                max = Integer.parseInt(limit);
            } catch (NumberFormatException e) {
                max = -1;
            }
            if (max < 1 || max > 200) throw new ApiException(HttpStatus.BAD_REQUEST, "limit must be a whole number from 1 to 200");
        }
        return DeadLettersResponse.of(deadLetters.newest(topic, max));
    }
}
