package com.imdb.common.model;

import com.imdb.common.contract.NewsFields;
import org.json.JSONObject;

public class News {
    String body;
    String head;
    String id;
    String id_actor;
    String link;
    String publishTime;

    public News(String body, String head, String id, String link, String publishTime, String id_actor) {
        this.body = body;
        this.head = head;
        this.id = id;
        this.link = link;
        this.publishTime = publishTime;
        this.id_actor = id_actor;
    }

    public News() {
    }

    public String getBody() {
        return body;
    }

    public String getHead() {
        return head;
    }

    public String getId() {
        return id;
    }

    public String getLink() {
        return link;
    }

    public String getPublishTime() {
        return publishTime;
    }

    public String getIdActor() {
        return id_actor;
    }

    public void setBody(String body) {
        this.body = body;
    }

    public void setHead(String head) {
        this.head = head;
    }

    public void setId(String id) {
        this.id = id;
    }

    public void setLink(String link) {
        this.link = link;
    }

    public void setPublishTime(String publishTime) {
        this.publishTime = publishTime;
    }

    /** Serialises to the NewsTopic wire format. Null fields are omitted (org.json semantics). */
    public String toJson(){
        JSONObject newsJson = new JSONObject();
        newsJson.put(NewsFields.BODY, body);
        newsJson.put(NewsFields.HEAD, head);
        newsJson.put(NewsFields.ID, id);
        newsJson.put(NewsFields.LINK, link);
        newsJson.put(NewsFields.PUBLISH_TIME, publishTime);
        newsJson.put(NewsFields.ID_ACTOR, id_actor);
        return newsJson.toString();
    }

    /**
     * Parses a NewsTopic record. Every field is required: a missing one throws
     * {@link org.json.JSONException}, which the consumer treats as a failed record.
     */
    public static News fromJson(String json){
        JSONObject newsJson = new JSONObject(json);
        return new News(
                newsJson.getString(NewsFields.BODY),
                newsJson.getString(NewsFields.HEAD),
                newsJson.getString(NewsFields.ID),
                newsJson.getString(NewsFields.LINK),
                newsJson.getString(NewsFields.PUBLISH_TIME),
                newsJson.getString(NewsFields.ID_ACTOR));
    }

    @Override
    public String toString() {
        return "News{" +
                "id='" + id + '\'' +
                ", head=" + head +
                ", body='" + body + '\'' +
                ", link='" + link + '\'' +
                ", publishTime='" + publishTime + '\'' +
                ", id_actor='" + id_actor + '\'' +
                '}';
    }
}
