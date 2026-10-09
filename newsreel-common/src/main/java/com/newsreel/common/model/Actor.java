package com.newsreel.common.model;

import com.newsreel.common.contract.ActorFields;
import org.json.JSONObject;

/**
 * An actor-index entry: the ActorTopic wire model (ADR-0032). Built from Wikidata by
 * IndexSync; keyed by the Wikidata item id, e.g. {@code Q36301} (ADR-0046).
 *
 * Required on the wire: {@code id}, {@code name}, {@code birthDate}. Optional:
 * {@code imdbId}, {@code deathDate}, {@code sitelinks}, {@code tmdbId}, {@code description}
 * (Wikidata's English one, e.g. "American actress (born 1982)") and {@code image} (a Wikimedia
 * Commons file name, from P18). Fields the codec
 * doesn't know are ignored.
 */
public class Actor {

    private final String id;
    private final String name;
    private final String birthDate;
    private String imdbId;
    private String deathDate;
    private Integer sitelinks;
    private String tmdbId;
    private String description;
    private String image;

    public Actor(String id, String name, String birthDate) {
        this.id = id;
        this.name = name;
        this.birthDate = birthDate;
    }

    /** An actor-index entry built from Wikidata. imdbId, deathDate and tmdbId may be null. */
    public static Actor fromIndex(String id, String imdbId, String name, String birthDate,
                                  String deathDate, int sitelinks, String tmdbId) {
        Actor actor = new Actor(id, name, birthDate);
        actor.imdbId = imdbId;
        actor.deathDate = deathDate;
        actor.sitelinks = sitelinks;
        actor.tmdbId = tmdbId;
        return actor;
    }

    /** The Wikidata item id, e.g. {@code Q36301}. */
    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getBirthDate() {
        return birthDate;
    }

    /** The IMDb person id, e.g. {@code nm0004266}, when Wikidata has one. */
    public String getImdbId() {
        return imdbId;
    }

    public String getDeathDate() {
        return deathDate;
    }

    public Integer getSitelinks() {
        return sitelinks;
    }

    public String getTmdbId() {
        return tmdbId;
    }

    /** Wikidata's English description, e.g. "American actress (born 1982)", or null. */
    public String getDescription() {
        return description;
    }

    /** A Wikimedia Commons file name, e.g. "Tom Hanks 2022.jpg" (P18), or null. */
    public String getImage() {
        return image;
    }

    /** Sets the optional description and image; returns this, for use after {@link #fromIndex}. */
    public Actor withDetails(String description, String image) {
        this.description = description;
        this.image = image;
        return this;
    }

    @Override
    public String toString() {
        return "Actor{id='" + id + "', name='" + name + "', birthDate='" + birthDate
                + "', imdbId='" + imdbId + "', deathDate='" + deathDate
                + "', sitelinks=" + sitelinks + ", tmdbId='" + tmdbId
                + "', description='" + description + "', image='" + image + "'}";
    }

    /** Serialises to the ActorTopic wire format. Null fields are omitted (org.json semantics). */
    public String toJson(){
        JSONObject actorJson = new JSONObject();
        actorJson.put(ActorFields.ID, id);
        actorJson.put(ActorFields.NAME, name);
        actorJson.put(ActorFields.BIRTH_DATE, birthDate);
        actorJson.put(ActorFields.IMDB_ID, imdbId);
        actorJson.put(ActorFields.DEATH_DATE, deathDate);
        actorJson.put(ActorFields.SITELINKS, sitelinks);
        actorJson.put(ActorFields.TMDB_ID, tmdbId);
        actorJson.put(ActorFields.DESCRIPTION, description);
        actorJson.put(ActorFields.IMAGE, image);
        return actorJson.toString();
    }

    /**
     * Parses an ActorTopic record. {@code id}, {@code name} and {@code birthDate} are
     * required: a missing one throws {@link org.json.JSONException}, which the consumer
     * treats as an undecodable record. Every other field is optional and comes back null.
     */
    public static Actor fromJson(String json){
        JSONObject actorJson = new JSONObject(json);
        Actor actor = new Actor(
                actorJson.getString(ActorFields.ID),
                actorJson.getString(ActorFields.NAME),
                actorJson.getString(ActorFields.BIRTH_DATE));
        actor.imdbId = optional(actorJson, ActorFields.IMDB_ID);
        actor.deathDate = optional(actorJson, ActorFields.DEATH_DATE);
        actor.sitelinks = actorJson.has(ActorFields.SITELINKS) ? actorJson.getInt(ActorFields.SITELINKS) : null;
        actor.tmdbId = optional(actorJson, ActorFields.TMDB_ID);
        actor.description = optional(actorJson, ActorFields.DESCRIPTION);
        actor.image = optional(actorJson, ActorFields.IMAGE);
        return actor;
    }

    private static String optional(JSONObject json, String field) {
        return json.has(field) ? json.getString(field) : null;
    }
}
