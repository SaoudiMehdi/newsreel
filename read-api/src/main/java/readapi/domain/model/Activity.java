package readapi.domain.model;

import java.time.LocalDate;
import java.util.List;

/**
 * An actor's stories per UTC day (ADR-0077), from {@code from} to {@code to} (today), oldest
 * first: {@code perDay.get(0)} is {@code from}.
 */
public record Activity(LocalDate from, LocalDate to, List<Integer> perDay) {

    public int total() {
        return perDay.stream().mapToInt(Integer::intValue).sum();
    }
}
