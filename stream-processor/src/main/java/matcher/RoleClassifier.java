package matcher;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Decides how each matched actor relates to an article (ADR-0039), with two free rules
 * measured on real articles in ADR-0038's phase-0 eval:
 *
 * <ol>
 *   <li><b>Headline:</b> an actor named in the title is the article's {@link Role#SUBJECT};
 *       one named only in the summary is {@link Role#MENTIONED} (co-stars in a list, a
 *       comparison, a credit in passing).</li>
 *   <li><b>Namesakes:</b> when several matched actors share the same name, only the one
 *       with the most Wikipedia sitelinks is kept; the others are left out of the result,
 *       because at most one of them is the person in the article.</li>
 * </ol>
 *
 * It can't tell a namesake when only one of them is indexed, or a subject named only in
 * the summary; those need the article's meaning (ADR-0038's optional Claude step).
 */
public final class RoleClassifier {

    public enum Role {
        SUBJECT, MENTIONED;

        /** The value stored in {@code news_by_actor.role}. */
        public String value() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    private RoleClassifier() {}

    /**
     * @param inTitle   actors matched in the article's title
     * @param inSummary actors matched in its summary (may overlap {@code inTitle})
     * @return every kept actor with its role, title matches first; namesakes that lost are absent
     */
    public static Map<String, Role> classify(Set<String> inTitle, Set<String> inSummary, NameIndex index) {
        Map<String, Role> roles = new LinkedHashMap<>();
        for (String id : inTitle) roles.put(id, Role.SUBJECT);
        for (String id : inSummary) roles.putIfAbsent(id, Role.MENTIONED);

        Map<String, List<String>> byName = roles.keySet().stream()
                .collect(Collectors.groupingBy(id -> String.valueOf(index.nameKey(id)), LinkedHashMap::new, Collectors.toList()));
        for (List<String> sameName : byName.values()) {
            if (sameName.size() < 2) continue;
            String keep = sameName.stream()
                    .max(Comparator.comparingInt(index::sitelinks).thenComparing(Comparator.<String>reverseOrder()))
                    .orElseThrow();
            sameName.stream().filter(id -> !id.equals(keep)).forEach(roles::remove);
        }
        return roles;
    }
}
