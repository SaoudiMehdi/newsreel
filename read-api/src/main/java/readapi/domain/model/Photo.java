package readapi.domain.model;

/**
 * The credit for an actor's photo, a Wikimedia Commons file (ADR-0065): who made it, under
 * which licence, and its page on Commons. Shown wherever the photo is.
 *
 * @param author            plain text, e.g. "Gage Skidmore"; null if the file doesn't say
 * @param licence           the licence's short name, e.g. "CC BY-SA 4.0"
 * @param licenceUrl        the licence's text, or null (public domain often has none)
 * @param sourceUrl         the file's page on Commons, which has the full details
 * @param attribution       the credit line the file asks for, word for word (Commons'
 *                          "Attribution"), shown instead of the author; null if it asks for none (ADR-0077)
 * @param personalityRights true when the file carries Commons' personality rights warning: the
 *                          person shown has rights over their image beyond the licence (ADR-0077)
 */
public record Photo(String author, String licence, String licenceUrl, String sourceUrl, String attribution,
                    boolean personalityRights) {

    /** Without an attribution line or personality rights warning. */
    public Photo(String author, String licence, String licenceUrl, String sourceUrl) {
        this(author, licence, licenceUrl, sourceUrl, null, false);
    }
}
