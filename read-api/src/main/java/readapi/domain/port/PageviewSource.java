package readapi.domain.port;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Wikipedia's most-read articles (ADR-0080): the Wikimedia pageviews API, whose data is CC0, and
 * the Wikidata item of each article. Implemented over HTTP; an in-memory fake in tests.
 */
public interface PageviewSource {

    /** An English Wikipedia article and its views on a day, most read first. */
    record TopArticle(String title, long views) {}

    /** The day's most-read English Wikipedia articles, most read first; empty if not published yet. */
    List<TopArticle> topArticles(LocalDate day);

    /** Each title's Wikidata item id ("Q36301"), following redirects; titles without one are left out. */
    Map<String, String> wikidataIds(List<String> titles);
}
