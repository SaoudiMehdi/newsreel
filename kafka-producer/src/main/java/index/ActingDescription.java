package index;

import java.util.regex.Pattern;

/**
 * Who counts as an actor (ADR-0074). The query takes every person whose Wikidata occupations
 * include actor, which brings in many people known for something else who appeared in a film
 * once: William Shakespeare, heads of state, footballers, most singers (15% of the index in
 * October 2026). Wikidata gives no main occupation, but its one-line English description
 * names what a person is known for, so it decides: acting, or a trade close to it.
 */
public final class ActingDescription {

    /** Acting, or a trade close to it whose people are usually in the entertainment news. */
    static final Pattern KEEP = Pattern.compile(
            "\\b(actor|actress|actors|actresses|performer|comedian|comedienne|filmmaker"
                    + "|film director|television director|presenter|television personality)\\b",
            Pattern.CASE_INSENSITIVE);

    private ActingDescription() {}

    /** True to keep the person. Without a description there's nothing to judge on: kept. */
    public static boolean keeps(String description) {
        return description == null || KEEP.matcher(description).find();
    }
}
