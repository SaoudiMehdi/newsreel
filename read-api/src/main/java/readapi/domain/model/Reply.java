package readapi.domain.model;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * A person's reply, published on their profile (ADR-0077): the right of reply, word for word
 * as they sent it. Plain text; paragraphs are separated by a blank line.
 *
 * @param date when it was published
 */
public record Reply(String text, LocalDate date) {

    /**
     * A reply file: an optional first line {@code Date: 2026-10-17}, then the text. Without a
     * date line, {@code fallback} (the file's date) is used. Null when there's no text.
     */
    public static Reply parse(List<String> lines, LocalDate fallback) {
        List<String> body = new ArrayList<>(lines);
        if (!body.isEmpty() && body.get(0).startsWith("﻿")) body.set(0, body.get(0).substring(1));
        LocalDate date = fallback;
        if (!body.isEmpty() && body.get(0).regionMatches(true, 0, "Date:", 0, 5)) {
            try {
                date = LocalDate.parse(body.get(0).substring(5).strip());
            } catch (java.time.format.DateTimeParseException e) {
                // not a date: the line is kept out, the file's date stands
            }
            body.remove(0);
        }
        // Lines joined, runs of blank lines kept as one paragraph break
        String text = String.join("\n", body).strip().replaceAll("\\n[ \\t]*\\n\\s*", "\n\n");
        return text.isEmpty() ? null : new Reply(text, date);
    }
}
