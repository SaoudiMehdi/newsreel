package com.newsreel.common.contract;

/** JSON field names of an ActorTopic record. See ADR-0005 / ADR-0024 / ADR-0032 / ADR-0046. */
public final class ActorFields {

    public static final String ID          = "id";       // the Wikidata item id (ADR-0046)
    public static final String NAME        = "name";
    public static final String BIRTH_DATE  = "birthDate";
    public static final String IMDB_ID     = "imdbId";
    public static final String DEATH_DATE  = "deathDate";
    public static final String SITELINKS   = "sitelinks";
    public static final String TMDB_ID     = "tmdbId";
    public static final String DESCRIPTION = "description";   // Wikidata's English description
    public static final String IMAGE       = "image";         // a Wikimedia Commons file name (P18)
    public static final String KNOWN_FOR   = "knownFor";      // up to 3 works they're cast in (P161), JSON (ADR-0080)
    public static final String AWARDS      = "awards";        // up to 3 awards received (P166), JSON (ADR-0080)

    private ActorFields() {}
}
