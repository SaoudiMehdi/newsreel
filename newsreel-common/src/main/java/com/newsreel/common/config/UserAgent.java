package com.newsreel.common.config;

/**
 * The User-Agent Newsreel sends to publishers, Wikidata and Wikimedia (ADR-0081): the product,
 * the component, and the page that explains the bot and how to reach the operator
 * ({@code BOT_INFO_URL}, the website's {@code /bot}). Nothing personal: no name, no repository.
 */
public final class UserAgent {

    private UserAgent() {}

    public static String of(String component) {
        return of(component, System.getenv("BOT_INFO_URL"));
    }

    static String of(String component, String infoUrl) {
        String base = "Newsreel/1.0 " + component;
        return infoUrl == null || infoUrl.isBlank() ? base : base + " (+" + infoUrl.strip() + ")";
    }
}
