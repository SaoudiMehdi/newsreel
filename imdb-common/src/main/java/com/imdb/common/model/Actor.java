package com.imdb.common.model;

import com.imdb.common.contract.ActorFields;
import org.json.JSONObject;

public class Actor {

    // Required on the wire: id (IMDb nm… id), name, birthDate.
    String id;
    String name;
    String birthDate;
    // Optional: set by the imdb8 producer only.
    String birthPlace;
    String gender;
    // Optional: set by the Wikidata IndexSync only (ADR-0032).
    String wikidataId;
    String deathDate;
    Integer sitelinks;
    String tmdbId;

    public Actor(){

    }

    public Actor(String id, String name, String birthDate, String birthPlace, String gender) {
        this.id = id;
        this.name = name;
        this.birthDate = birthDate;
        this.birthPlace = birthPlace;
        this.gender = gender;
    }

    /** An actor-index entry built from Wikidata (ADR-0032). deathDate and tmdbId may be null. */
    public static Actor fromIndex(String id, String wikidataId, String name, String birthDate,
                                  String deathDate, int sitelinks, String tmdbId) {
        Actor actor = new Actor(id, name, birthDate, null, null);
        actor.wikidataId = wikidataId;
        actor.deathDate = deathDate;
        actor.sitelinks = sitelinks;
        actor.tmdbId = tmdbId;
        return actor;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getBirthDate() {
        return birthDate;
    }

    public void setBirthDate(String birthDate) {
        this.birthDate = birthDate;
    }

    public String getBirthPlace() {
        return birthPlace;
    }

    public void setBirthPlace(String birthPlace) {
        this.birthPlace = birthPlace;
    }

    public String getGender() {
        return gender;
    }

    public void setGender(String gender) {
        this.gender = gender;
    }

    public String getWikidataId() {
        return wikidataId;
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

    @Override
    public String toString() {
        return "Actor{" +
                "id='" + id + '\'' +
                ", name='" + name + '\'' +
                ", birthDate='" + birthDate + '\'' +
                ", birthPlace='" + birthPlace + '\'' +
                ", gender='" + gender + '\'' +
                ", wikidataId='" + wikidataId + '\'' +
                ", deathDate='" + deathDate + '\'' +
                ", sitelinks=" + sitelinks +
                ", tmdbId='" + tmdbId + '\'' +
                '}';
    }

    /** Serialises to the ActorTopic wire format. Null fields are omitted (org.json semantics). */
    public String toJson(){
        JSONObject actorJson = new JSONObject();
        actorJson.put(ActorFields.ID, id);
        actorJson.put(ActorFields.NAME, name);
        actorJson.put(ActorFields.BIRTH_DATE, birthDate);
        actorJson.put(ActorFields.BIRTH_PLACE, birthPlace);
        actorJson.put(ActorFields.GENDER, gender);
        actorJson.put(ActorFields.WIKIDATA_ID, wikidataId);
        actorJson.put(ActorFields.DEATH_DATE, deathDate);
        actorJson.put(ActorFields.SITELINKS, sitelinks);
        actorJson.put(ActorFields.TMDB_ID, tmdbId);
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
                actorJson.getString(ActorFields.BIRTH_DATE),
                optional(actorJson, ActorFields.BIRTH_PLACE),
                optional(actorJson, ActorFields.GENDER));
        actor.wikidataId = optional(actorJson, ActorFields.WIKIDATA_ID);
        actor.deathDate = optional(actorJson, ActorFields.DEATH_DATE);
        actor.sitelinks = actorJson.has(ActorFields.SITELINKS) ? actorJson.getInt(ActorFields.SITELINKS) : null;
        actor.tmdbId = optional(actorJson, ActorFields.TMDB_ID);
        return actor;
    }

    private static String optional(JSONObject json, String field) {
        return json.has(field) ? json.getString(field) : null;
    }

    public String[] toArray(){
        return new String[]{id, name, birthDate, birthPlace, gender};
    }
}
