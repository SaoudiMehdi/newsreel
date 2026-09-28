package com.imdb.common.model;

import com.imdb.common.contract.ActorFields;
import org.json.JSONObject;

public class Actor {

    String id;
    String name;
    String birthDate;
    String birthPlace;
    String gender;

    public Actor(){

    }

    public Actor(String id, String name, String birthDate, String birthPlace, String gender) {
        this.id = id;
        this.name = name;
        this.birthDate = birthDate;
        this.birthPlace = birthPlace;
        this.gender = gender;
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


    @Override
    public String toString() {
        return "Actor{" +
                "id='" + id + '\'' +
                ", name='" + name + '\'' +
                ", birthDate='" + birthDate + '\'' +
                ", birthPlace='" + birthPlace + '\'' +
                ", gender='" + gender + '\'' +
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
        return actorJson.toString();
    }

    /**
     * Parses an ActorTopic record. Every field is required: a missing one throws
     * {@link org.json.JSONException}, which the consumer treats as a failed record.
     */
    public static Actor fromJson(String json){
        JSONObject actorJson = new JSONObject(json);
        return new Actor(
                actorJson.getString(ActorFields.ID),
                actorJson.getString(ActorFields.NAME),
                actorJson.getString(ActorFields.BIRTH_DATE),
                actorJson.getString(ActorFields.BIRTH_PLACE),
                actorJson.getString(ActorFields.GENDER));
    }

    public String[] toArray(){
        return new String[]{id, name, birthDate, birthPlace, gender};
    }
}
