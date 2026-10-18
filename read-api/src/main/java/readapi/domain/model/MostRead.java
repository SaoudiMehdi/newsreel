package readapi.domain.model;

import java.time.LocalDate;
import java.util.List;

/**
 * The actors most read about on English Wikipedia on {@code day} (ADR-0080): a second sign of
 * interest, next to the news, never instead of it. {@code views} is that day's page views.
 */
public record MostRead(LocalDate day, List<Entry> actors) {

    public record Entry(String actorId, long views) {}

    public static MostRead none(LocalDate day) {
        return new MostRead(day, List.of());
    }
}
