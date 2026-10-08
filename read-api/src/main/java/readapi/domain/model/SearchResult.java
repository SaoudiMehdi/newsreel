package readapi.domain.model;

import java.util.List;

/**
 * Actors matching a name search, most notable first. {@code approximate} when nothing
 * matched exactly and these are close spellings instead (a typo in the query).
 */
public record SearchResult(List<Actor> actors, boolean approximate) {

    public static final SearchResult NONE = new SearchResult(List.of(), false);
}
