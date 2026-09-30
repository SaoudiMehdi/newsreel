package index;

/**
 * The actor-index query (ADR-0032, ADR-0035): humans with an actor / film actor /
 * television actor occupation, an IMDb person id, a day-precision birth date, an English
 * label and at least {@code minSitelinks} Wikipedia sitelinks.
 *
 * One row per person: GROUP BY with deterministic aggregates collapses the duplicates that
 * several occupations, IMDb ids or birth-date statements would otherwise produce.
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
                SELECT ?p (MIN(?imdbId) AS ?imdb) (SAMPLE(?label) AS ?name) (MIN(?dobValue) AS ?dob)
                       (MIN(?dodValue) AS ?dod) (MIN(?tmdbId) AS ?tmdb) (MAX(?linkCount) AS ?links) WHERE {
                  VALUES ?occ { wd:Q33999 wd:Q10800557 wd:Q10798782 }
                  ?p wdt:P106 ?occ .
                  ?p wdt:P31 wd:Q5 .
                  ?p wdt:P345 ?imdbId . FILTER(STRSTARTS(?imdbId, "nm"))
                  ?p p:P569 ?st . ?st psv:P569 ?v . ?v wikibase:timeValue ?dobValue . ?v wikibase:timePrecision 11 .
                  ?p wikibase:sitelinks ?linkCount .
                  FILTER(xsd:integer(?linkCount) >= MIN_SITELINKS)
                  ?p rdfs:label ?label . FILTER(LANG(?label) = "en")
                  OPTIONAL { ?p wdt:P570 ?dodValue . }
                  OPTIONAL { ?p wdt:P4985 ?tmdbId . }
                }
                GROUP BY ?p
                """.replace("MIN_SITELINKS", Integer.toString(minSitelinks));
    }
}
