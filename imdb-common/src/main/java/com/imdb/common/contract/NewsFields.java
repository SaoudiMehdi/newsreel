package com.imdb.common.contract;

/** JSON field names of a NewsTopic record. See ADR-0005 / ADR-0024. */
public final class NewsFields {

    public static final String ID           = "id";
    public static final String BODY         = "body";
    public static final String HEAD         = "head";
    public static final String LINK         = "link";
    public static final String PUBLISH_TIME = "publishTime";
    public static final String ID_ACTOR     = "id_actor";

    private NewsFields() {}
}
