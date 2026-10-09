package index;

/**
 * The actor-index query (ADR-0032, ADR-0035, ADR-0046): humans with an actor / film actor /
 * television actor occupation, a day-precision birth date, a name label and at least
 * {@code minSitelinks} Wikipedia sitelinks. Each is identified by its Wikidata item; the
 * IMDb person id is optional, kept for linking out.
 *
 * The name is the English label, or else the {@code mul} label: Wikidata now keeps a name
 * that is the same in every language under {@code mul} and drops the redundant {@code en}
 * one. Requiring {@code en} lost about 5% of well-known actors, Anne Hathaway among them.
 *
 * One row per person: GROUP BY with deterministic aggregates collapses the duplicates that
 * several occupations, IMDb ids or birth-date statements would otherwise produce.
 *
 * Each actor also gets its English description ("American actress (born 1982)") and a
 * Wikimedia Commons image (P18), when Wikidata has them: about 99.9% and 68% of the index.
 *
 * Written for QLever, which needs explicit PREFIXes and an explicit integer cast on
 * {@code wikibase:sitelinks} (a plain {@code >= 5} matches nothing there).
 */
public final class WikidataActorQuery {

    private WikidataActorQuery() {}

    public static String build(int minSitelinks) {
        if (minSitelinks < 0) throw new IllegalArgumentException("minSitelinks must be >= 0");
        return """
                PREFIX wd: <http://www.wikidata.org/entity/>
                PREFIX wdt: <http://www.wikidata.org/prop/direct/>
                PREFIX p: <http://www.wikidata.org/prop/>
                PREFIX psv: <http://www.wikidata.org/prop/statement/value/>
                PREFIX wikibase: <http://wikiba.se/ontology#>
                PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                PREFIX xsd: <http://www.w3.org/2001/XMLSchema#>
                PREFIX schema: <http://schema.org/>
                SELECT ?p (MIN(?imdbId) AS ?imdb) (SAMPLE(?label) AS ?name) (MIN(?dobValue) AS ?dob)
                       (MIN(?dodValue) AS ?dod) (MIN(?tmdbId) AS ?tmdb) (MAX(?linkCount) AS ?links)
                       (SAMPLE(?desc) AS ?description) (MIN(?img) AS ?image) WHERE {
                  VALUES ?occ { wd:Q33999 wd:Q10800557 wd:Q10798782 }
                  ?p wdt:P106 ?occ .
                  ?p wdt:P31 wd:Q5 .
                  ?p p:P569 ?st . ?st psv:P569 ?v . ?v wikibase:timeValue ?dobValue . ?v wikibase:timePrecision 11 .
                  ?p wikibase:sitelinks ?linkCount .
                  FILTER(xsd:integer(?linkCount) >= MIN_SITELINKS)
                  OPTIONAL { ?p rdfs:label ?enLabel . FILTER(LANG(?enLabel) = "en") }
                  OPTIONAL { ?p rdfs:label ?mulLabel . FILTER(LANG(?mulLabel) = "mul") }
                  BIND(COALESCE(?enLabel, ?mulLabel) AS ?label)
                  FILTER(BOUND(?label))
                  OPTIONAL { ?p wdt:P345 ?imdbId . FILTER(STRSTARTS(?imdbId, "nm")) }
                  OPTIONAL { ?p wdt:P570 ?dodValue . }
                  OPTIONAL { ?p wdt:P4985 ?tmdbId . }
                  OPTIONAL { ?p schema:description ?desc . FILTER(LANG(?desc) = "en") }
                  OPTIONAL { ?p wdt:P18 ?img . }
                }
                GROUP BY ?p
                """.replace("MIN_SITELINKS", Integer.toString(minSitelinks));
    }
}
