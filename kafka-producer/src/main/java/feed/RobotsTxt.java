package feed;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * A site's robots.txt rules for one crawler (RFC 9309, ADR-0077): the group naming the
 * crawler's product token if there is one, else the {@code *} group. Within the group the
 * longest matching rule wins, and Allow beats Disallow on a tie; {@code *} matches any run of
 * characters and a final {@code $} anchors the end. Anything else (sitemaps, crawl delays,
 * unknown lines) is ignored.
 */
public final class RobotsTxt {

    /** No robots.txt (a 4xx): everything is allowed. */
    public static final RobotsTxt ALLOW_ALL = new RobotsTxt(List.of());

    /** A robots.txt that can't be read (a 5xx, the network): nothing is allowed (RFC 9309 2.3.1.4). */
    public static final RobotsTxt DISALLOW_ALL = new RobotsTxt(List.of(new Rule(false, "/", Pattern.compile(Pattern.quote("/")))));

    private record Rule(boolean allow, String path, Pattern pattern) {}

    private final List<Rule> rules;

    private RobotsTxt(List<Rule> rules) {
        this.rules = rules;
    }

    /** The rules {@code text} gives the crawler whose product token is {@code token}, e.g. "Newsreel". */
    public static RobotsTxt parse(String text, String token) {
        String me = token.toLowerCase(Locale.ROOT);
        List<Rule> mine = null, any = null, current = null;
        boolean inAgents = false;   // consecutive user-agent lines share one group
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.replaceFirst("#.*", "").strip();
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            String field = line.substring(0, colon).strip().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).strip();
            if (field.equals("user-agent")) {
                if (!inAgents) current = new ArrayList<>();
                inAgents = true;
                String agent = value.toLowerCase(Locale.ROOT);
                if (agent.equals("*") && any == null) any = current;
                else if (!agent.isEmpty() && !agent.equals("*") && me.contains(agent) && mine == null) mine = current;
            } else if (field.equals("allow") || field.equals("disallow")) {
                inAgents = false;
                if (current == null || value.isEmpty()) continue;   // "Disallow:" with no path allows all
                current.add(new Rule(field.equals("allow"), value, pattern(value)));
            } else {
                inAgents = false;
            }
        }
        List<Rule> chosen = mine != null ? mine : any;
        return chosen == null ? ALLOW_ALL : new RobotsTxt(List.copyOf(chosen));
    }

    /** True when the crawler may fetch {@code path} (with its query, if any). */
    public boolean allows(String path) {
        Rule best = null;
        for (Rule rule : rules) {
            if (!rule.pattern().matcher(path).lookingAt()) continue;
            if (best == null || rule.path().length() > best.path().length()
                    || (rule.path().length() == best.path().length() && rule.allow())) {
                best = rule;
            }
        }
        return best == null || best.allow();
    }

    private static Pattern pattern(String path) {
        boolean anchored = path.endsWith("$");
        String body = anchored ? path.substring(0, path.length() - 1) : path;
        StringBuilder regex = new StringBuilder();
        for (String part : body.split("\\*", -1)) {
            if (!regex.isEmpty()) regex.append(".*");
            regex.append(Pattern.quote(part));
        }
        if (anchored) regex.append("$");
        return Pattern.compile(regex.toString());
    }
}
