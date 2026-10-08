package readapi.domain.model;

import java.time.Instant;

/**
 * Where a newest-first page of news ended (ADR-0056): the last row's {@code publishedAt} and
 * {@code newsId}, the two clustering columns of {@code news_by_actor} and {@code news_by_day}
 * ({@code publishedAt DESC, newsId ASC}). The next page starts right after that row, so
 * articles that share a second are neither skipped nor repeated.
 *
 * @param newsId null for a cursor that is only a time: everything strictly before it
 */
public record PageCursor(Instant publishedAt, String newsId) {

    private static final char SEPARATOR = '~';

    /** The cursor just after this row. */
    public static PageCursor after(Instant publishedAt, String newsId) {
        return new PageCursor(publishedAt, newsId);
    }

    /** True if a row at ({@code at}, {@code id}) comes after this cursor in newest-first order. */
    public boolean admits(Instant at, String id) {
        return at.isBefore(publishedAt) || (newsId != null && at.equals(publishedAt) && id.compareTo(newsId) > 0);
    }

    /** The text form the API returns as {@code next} and takes as {@code before}: "2026-10-04T08:00:00Z~&lt;newsId&gt;". */
    public String token() {
        return newsId == null ? publishedAt.toString() : publishedAt.toString() + SEPARATOR + newsId;
    }

    /** The time part of a token, or the whole token when it has no news id. */
    public static String timePart(String token) {
        int i = token.indexOf(SEPARATOR);
        return i < 0 ? token : token.substring(0, i);
    }

    /** The news id part of a token, or null when it has none. */
    public static String idPart(String token) {
        int i = token.indexOf(SEPARATOR);
        return i < 0 ? null : token.substring(i + 1);
    }
}
