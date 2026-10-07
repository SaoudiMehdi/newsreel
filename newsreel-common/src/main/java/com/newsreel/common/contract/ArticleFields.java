package com.newsreel.common.contract;

/** JSON field names of a NewsTopic record: one article from a feed (ADR-0033). */
public final class ArticleFields {

    public static final String ID           = "id";
    public static final String LINK         = "link";
    public static final String TITLE        = "title";
    public static final String SUMMARY      = "summary";
    public static final String SOURCE       = "source";
    public static final String PUBLISHED_AT = "publishedAt";

    private ArticleFields() {}
}
