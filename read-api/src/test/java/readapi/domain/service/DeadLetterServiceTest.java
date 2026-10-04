package readapi.domain.service;

import org.junit.jupiter.api.Test;
import readapi.domain.model.DeadLetter;
import readapi.domain.model.DeadLetterPage;
import readapi.domain.port.InMemoryDeadLetterReader;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DeadLetterServiceTest {

    private static DeadLetter letter(String topic, long offset, String failedAt) {
        return new DeadLetter(topic, 0, offset, "k" + offset, "{bad", "org.json.JSONException", "bad JSON", "",
                "NewsMatcher", failedAt == null ? null : Instant.parse(failedAt));
    }

    private final InMemoryDeadLetterReader reader = new InMemoryDeadLetterReader();
    private final DeadLetterService service = new DeadLetterService(reader);

    @Test
    void newestFirstWithTheRetainedTotal() {
        reader.letters.addAll(List.of(letter("NewsTopic", 1, "2026-10-01T00:00:00Z"),
                letter("ActorTopic", 2, "2026-10-03T00:00:00Z"), letter("NewsTopic", 3, "2026-10-02T00:00:00Z")));
        DeadLetterPage page = service.newest(null, 50);
        assertEquals(3, page.retained());
        assertEquals(List.of(2L, 3L, 1L), page.letters().stream().map(DeadLetter::originalOffset).toList());
    }

    @Test
    void filtersBySourceTopicOverAWiderWindow() {
        reader.letters.addAll(List.of(letter("NewsTopic", 1, "2026-10-01T00:00:00Z"),
                letter("ActorTopic", 2, "2026-10-03T00:00:00Z")));
        DeadLetterPage page = service.newest("NewsTopic", 10);
        assertEquals(List.of(1L), page.letters().stream().map(DeadLetter::originalOffset).toList());
        assertEquals(2, page.retained(), "the total is before filtering");
        assertEquals(DeadLetterService.FILTER_WINDOW, reader.lastMax);
    }

    @Test
    void limitApplies() {
        for (int i = 0; i < 5; i++) reader.letters.add(letter("NewsTopic", i, "2026-10-0" + (i + 1) + "T00:00:00Z"));
        assertEquals(List.of(4L, 3L), service.newest(null, 2).letters().stream().map(DeadLetter::originalOffset).toList());
    }

    @Test
    void anEnvelopeWithoutATimeGoesLast() {
        reader.letters.addAll(List.of(letter("NewsTopic", 1, null), letter("NewsTopic", 2, "2026-10-01T00:00:00Z")));
        assertEquals(List.of(2L, 1L), service.newest(null, 10).letters().stream().map(DeadLetter::originalOffset).toList());
    }
}
