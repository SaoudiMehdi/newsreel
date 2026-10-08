package matcher;

import java.util.Comparator;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * The {@code actors} column of {@code news_by_day} (ADR-0051): the actors an article names,
 * as {@code "Q36301:subject Q123:mentioned"}. Ids only, not names: the read API resolves
 * names from its index, so a renamed actor shows its current name.
 *
 * The order is deterministic (subjects first, then by id), so a replayed record rewrites
 * exactly the same value.
 */
public final class ActorRefs {

    private ActorRefs() {}

    public static String encode(Map<String, RoleClassifier.Role> roles) {
        return roles.entrySet().stream()
                .sorted(Comparator.comparing((Map.Entry<String, RoleClassifier.Role> e) ->
                                e.getValue() == RoleClassifier.Role.SUBJECT ? 0 : 1)
                        .thenComparing(Map.Entry::getKey))
                .map(e -> e.getKey() + ":" + e.getValue().value())
                .collect(Collectors.joining(" "));
    }
}
