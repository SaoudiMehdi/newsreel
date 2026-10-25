package index;

/**
 * The works and awards of the actors in the index (ADR-0080): two QLever queries run after the
 * actor query, one row per actor each. They select the same people as {@link WikidataActorQuery}
 * (humans with an acting occupation and at least {@code minSitelinks} sitelinks), so every
 * indexed actor is covered; the few extra rows (no exact birth date) are ignored.
 *
 * <ul>
 *   <li><b>Known for:</b> films and series that list the actor as cast member (P161) and have
 *       at least {@value #MIN_WORK_SITELINKS} Wikipedia sitelinks, with their English title and
 *       the year of their earliest publication date (P577).</li>
 *   <li><b>What ranks them</b> (ADR-0084): works cited in the actor's awards and nominations
 *       ("for work", P1686), then those named as their notable works (P800), come first in
 *       known-for; awards given for a work come first in awards. Popularity alone put a cameo in
 *       a famous film, or an honour such as Time 100, first.</li>
 *   <li><b>Awards:</b> awards they received (P166) with at least {@value #MIN_AWARD_SITELINKS}
 *       sitelinks and an English label, that Wikidata classes as an award (Q618779): not a
 *       festival or a sports title. Never an "award for worst" (Q97597352) such as a Razzie: it
 *       is given for a work, and so would come first (ADR-0084).</li>
 * </ul>
 *
 * Each actor's entries come as one string: entries separated by U+001F, fields by U+001E,
 * the item's sitelinks last, so {@link CreditsParser} can keep the best known three. Duplicates
 * (several dates, several occupations) are collapsed in a subquery: without it, the answer was
 * 76 MB instead of 14. All Wikidata, CC0.
 */
public final class WikidataCreditsQuery {

    /** Works below this are too obscure to say what an actor is known for. */
    static final int MIN_WORK_SITELINKS = 20;
    /** Awards below this are mostly local or minor. */
    static final int MIN_AWARD_SITELINKS = 10;

    private static final String PREFIXES = """
            PREFIX wd: <http://www.wikidata.org/entity/>
            PREFIX wdt: <http://www.wikidata.org/prop/direct/>
            PREFIX p: <http://www.wikidata.org/prop/>
            PREFIX ps: <http://www.wikidata.org/prop/statement/>
            PREFIX pq: <http://www.wikidata.org/prop/qualifier/>
            PREFIX wikibase: <http://wikiba.se/ontology#>
            PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
            PREFIX xsd: <http://www.w3.org/2001/XMLSchema#>
            """;

    private static final String ACTORS = """
              ?p wdt:P31 wd:Q5 .
              ?p wikibase:sitelinks ?pl . FILTER(xsd:integer(?pl) >= MIN_SITELINKS)
              FILTER EXISTS { VALUES ?occ { wd:Q33999 wd:Q10800557 wd:Q10798782 } ?p wdt:P106 ?occ }
            """;

    private WikidataCreditsQuery() {}

    /** One row per actor: {@code ?p}, and {@code ?entries} of "item␞title␞year␞sitelinks". */
    public static String knownFor(int minSitelinks) {
        return PREFIXES + """
                SELECT ?p (GROUP_CONCAT(?entry; SEPARATOR="\\u001F") AS ?entries) WHERE {
                  {
                    SELECT ?p ?work ?title ?wl (MIN(SUBSTR(STR(?date), 1, 4)) AS ?year) WHERE {
                ACTORS
                      ?work wdt:P161 ?p .
                      ?work wikibase:sitelinks ?wl . FILTER(xsd:integer(?wl) >= MIN_WORK)
                      ?work rdfs:label ?title . FILTER(LANG(?title) = "en")
                      OPTIONAL { ?work wdt:P577 ?date }
                    }
                    GROUP BY ?p ?work ?title ?wl
                  }
                  BIND(CONCAT(STR(?work), "\\u001E", ?title, "\\u001E", COALESCE(?year, ""), "\\u001E", STR(?wl)) AS ?entry)
                }
                GROUP BY ?p
                """.replace("ACTORS", ACTORS)
                .replace("MIN_SITELINKS", check(minSitelinks))
                .replace("MIN_WORK", Integer.toString(MIN_WORK_SITELINKS));
    }

    /** One row per actor: {@code ?p}, and {@code ?entries} of "item␞label␞sitelinks". */
    public static String awards(int minSitelinks) {
        return PREFIXES + """
                SELECT ?p (GROUP_CONCAT(?entry; SEPARATOR="\\u001F") AS ?entries) WHERE {
                  {
                    SELECT DISTINCT ?p ?award ?label ?al WHERE {
                ACTORS
                      ?p wdt:P166 ?award .
                      ?award wikibase:sitelinks ?al . FILTER(xsd:integer(?al) >= MIN_AWARD)
                      ?award rdfs:label ?label . FILTER(LANG(?label) = "en")
                      FILTER EXISTS { ?award wdt:P31/wdt:P279* wd:Q618779 }
                      FILTER NOT EXISTS { ?award (wdt:P31|wdt:P279)/wdt:P279* wd:Q97597352 }
                    }
                  }
                  BIND(CONCAT(STR(?award), "\\u001E", ?label, "\\u001E", STR(?al)) AS ?entry)
                }
                GROUP BY ?p
                """.replace("ACTORS", ACTORS)
                .replace("MIN_SITELINKS", check(minSitelinks))
                .replace("MIN_AWARD", Integer.toString(MIN_AWARD_SITELINKS));
    }

    /** Works cited in the actor's awards and nominations ("for work", P1686): see {@link #items}. */
    public static String citedWorks(int minSitelinks) {
        return items(minSitelinks, """
                      { ?p p:P1411 ?nominated . ?nominated pq:P1686 ?item }
                      UNION { ?p p:P166 ?received . ?received pq:P1686 ?item }
                """);
    }

    /** Works Wikidata names as the actor's notable works (P800): see {@link #items}. */
    public static String notableWorks(int minSitelinks) {
        return items(minSitelinks, """
                      ?p wdt:P800 ?item .
                """);
    }

    /** Awards the actor received for a work (P166 with P1686): see {@link #items}. */
    public static String awardsForWork(int minSitelinks) {
        return items(minSitelinks, """
                      ?p p:P166 ?received . ?received ps:P166 ?item ; pq:P1686 ?work .
                """);
    }

    /**
     * One row per actor: {@code ?p}, and {@code ?entries} of the {@code ?item}s the pattern finds,
     * separated by U+001F (ADR-0084). Queries of their own, each under a few seconds: folded
     * into {@link #knownFor} they took QLever past its time limit.
     */
    private static String items(int minSitelinks, String pattern) {
        return PREFIXES + """
                SELECT ?p (GROUP_CONCAT(STR(?item); SEPARATOR="\\u001F") AS ?entries) WHERE {
                  {
                    SELECT DISTINCT ?p ?item WHERE {
                ACTORS
                PATTERN
                    }
                  }
                }
                GROUP BY ?p
                """.replace("ACTORS", ACTORS)
                .replace("PATTERN", pattern)
                .replace("MIN_SITELINKS", check(minSitelinks));
    }

    private static String check(int minSitelinks) {
        if (minSitelinks < 0) throw new IllegalArgumentException("minSitelinks must be >= 0");
        return Integer.toString(minSitelinks);
    }
}
