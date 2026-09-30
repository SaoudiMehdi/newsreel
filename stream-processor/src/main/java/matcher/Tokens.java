package matcher;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Splits text into word tokens, the same way for actor names and article text, so a name
 * matches wherever its words appear consecutively (ADR-0033). Case is kept: matching is
 * case-sensitive.
 *
 * - Letters and digits, with inner apostrophes and hyphens kept: "Nyong'o", "Canals-Barrera".
 * - Everything else separates tokens, so "J. T. Walsh" and "J.T. Walsh" both give J, T, Walsh.
 * - In article text only, a possessive "'s" is dropped: "Pugh's" matches "Pugh".
 */
public final class Tokens {

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+(?:['\\-][\\p{L}\\p{N}]+)*");

    private Tokens() {}

    public static List<String> ofName(String name) {
        return split(name, false);
    }

    public static List<String> ofText(String text) {
        return split(text, true);
    }

    /** The lookup key for a token sequence. */
    public static String key(List<String> tokens) {
        return String.join(" ", tokens);
    }

    private static List<String> split(String text, boolean dropPossessive) {
        List<String> tokens = new ArrayList<>();
        if (text == null) return tokens;
        // Curly apostrophes are normal in feed titles ("Pugh’s").
        Matcher m = WORD.matcher(text.replace('’', '\'').replace('‘', '\''));
        while (m.find()) {
            String token = m.group();
            if (dropPossessive && token.endsWith("'s") && token.length() > 2) {
                token = token.substring(0, token.length() - 2);
            }
            tokens.add(token);
        }
        return tokens;
    }
}
