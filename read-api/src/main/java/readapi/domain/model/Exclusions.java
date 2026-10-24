package readapi.domain.model;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What must never be shown (ADR-0075): people who objected, articles taken down, wrong
 * matches, photos removed. Read from the operator's exclusions file, one entry per line:
 * <pre>
 *   actor Q123                  a person who objected: no profile, no mention anywhere
 *   article &lt;64-hex news id&gt;    an article taken down
 *   link &lt;64-hex news id&gt; Q123  a wrong match: that article isn't about that actor
 *   photo Q123                  the actor is shown with their initials, not their photo
 *   source variety.com          a publisher who opted out: none of its stories are shown (ADR-0081);
 *                               named as its stories show it, e.g. bbc.co.uk/news (ADR-0083)
 * </pre>
 * Blank lines and {@code #} comments are ignored. A malformed line is reported, never guessed.
 */
public record Exclusions(Set<String> actors, Set<String> articles, Set<String> links, Set<String> photos,
                         Set<String> sources, List<String> malformed) {

    public static final Exclusions NONE = new Exclusions(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), List.of());

    private static final Pattern ACTOR_ID = Pattern.compile("Q\\d{1,12}");
    private static final Pattern NEWS_ID = Pattern.compile("[0-9a-f]{64}");
    // A host, or the credit a publisher asks for, such as "bbc.co.uk/news" (ADR-0083)
    private static final Pattern SOURCE = Pattern.compile("[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+(/[A-Za-z0-9-]+)*");

    public static Exclusions parse(List<String> lines) {
        Set<String> actors = new HashSet<>(), articles = new HashSet<>(), links = new HashSet<>(), photos = new HashSet<>();
        Set<String> sources = new HashSet<>();
        List<String> malformed = new java.util.ArrayList<>();
        for (String raw : lines) {
            // A byte-order mark (Windows editors add one) would hide the first line's keyword
            String line = raw.replace("\uFEFF", "").replaceFirst("#.*", "").strip();
            if (line.isEmpty()) continue;
            String[] p = line.split("\\s+");
            String kind = p[0];
            if (p.length == 2 && kind.equals("actor") && isActor(p[1])) {
                actors.add(p[1]);
            } else if (p.length == 2 && kind.equals("photo") && isActor(p[1])) {
                photos.add(p[1]);
            } else if (p.length == 2 && kind.equals("article") && isNews(p[1])) {
                articles.add(p[1]);
            } else if (p.length == 2 && kind.equals("source") && isSource(p[1])) {
                sources.add(p[1].toLowerCase(java.util.Locale.ROOT));
            } else if (p.length == 3 && kind.equals("link") && isNews(p[1]) && isActor(p[2])) {
                links.add(link(p[1], p[2]));
            } else {
                malformed.add(raw.strip());
            }
        }
        return new Exclusions(Set.copyOf(actors), Set.copyOf(articles), Set.copyOf(links), Set.copyOf(photos),
                Set.copyOf(sources), List.copyOf(malformed));
    }

    /** True when the article may name this actor: neither excluded, nor the pair. */
    public boolean shows(String newsId, String actorId) {
        return !actors.contains(actorId) && !articles.contains(newsId) && !links.contains(link(newsId, actorId));
    }

    /** True when the publisher at this host opted out: nothing of theirs is shown. */
    public boolean hidesSource(String source) {
        return source != null && sources.contains(source.toLowerCase(java.util.Locale.ROOT));
    }

    private static boolean isActor(String s) {
        return ACTOR_ID.matcher(s).matches();
    }

    private static boolean isSource(String s) {
        return SOURCE.matcher(s).matches();
    }

    private static boolean isNews(String s) {
        return NEWS_ID.matcher(s).matches();
    }

    private static String link(String newsId, String actorId) {
        return newsId + " " + actorId;
    }
}
