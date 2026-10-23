package readapi.infrastructure.config;

/**
 * The User-Agent the read API sends to Wikimedia (ADR-0081), as newsreel-common's UserAgent
 * does for the pipeline: the product, the component, and the page that explains the bot
 * ({@code BOT_INFO_URL}). Nothing personal: no name, no repository.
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
