package com.imdb.common.contract;

/** JSON field names of an ActorTopic record. See ADR-0005 / ADR-0024. */
public final class ActorFields {

    public static final String ID          = "id";
    public static final String NAME        = "name";
    public static final String BIRTH_DATE  = "birthDate";
    public static final String BIRTH_PLACE = "birthPlace";
    public static final String GENDER      = "gender";

    private ActorFields() {}
}
