package index;

import com.newsreel.common.model.Actor;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * What a daily sync has to publish (ADR-0042): the actors that are new or changed since the
 * index already in ActorTopic, and the ids that left it. Unchanged actors aren't republished,
 * so a typical day sends hundreds of records instead of ~80k.
 *
 * Actors are compared by a 64-bit {@link #fingerprint} of their index fields, so the current
 * index costs ~8 MB to hold rather than ~80k full objects.
 */
public final class IndexDelta {

    /**
     * @param upserts           new or changed actors, to publish
     * @param removals          ids no longer in the index, to publish as tombstones
     * @param unchanged         actors identical to what ActorTopic already holds
     * @param removalsWithheld  ids that left the index but weren't removed: more than the
     *                          allowed share left at once, which looks like a bad answer
     */
    public record Result(List<Actor> upserts, List<String> removals, int unchanged, int removalsWithheld) {}

    private IndexDelta() {}

    /**
     * @param current            fingerprint per actor id of the index in ActorTopic (empty on a fresh install)
     * @param fresh              the index just fetched
     * @param maxRemovalFraction largest share of {@code current} that may be removed in one run
     */
    public static Result compute(Map<String, Long> current, List<Actor> fresh, double maxRemovalFraction) {
        List<Actor> upserts = new ArrayList<>();
        Set<String> seen = new HashSet<>(fresh.size() * 2);
        int unchanged = 0;
        for (Actor actor : fresh) {
            seen.add(actor.getId());
            Long before = current.get(actor.getId());
            if (before != null && before == fingerprint(actor)) {
                unchanged++;
            } else {
                upserts.add(actor);
            }
        }
        List<String> removals = new ArrayList<>();
        for (String id : current.keySet()) {
            if (!seen.contains(id)) removals.add(id);
        }
        removals.sort(null);
        if (!current.isEmpty() && removals.size() > maxRemovalFraction * current.size()) {
            return new Result(upserts, List.of(), unchanged, removals.size());
        }
        return new Result(upserts, removals, unchanged, 0);
    }

    /**
     * 64-bit FNV-1a over the fields the index sets. Works and awards (ADR-0080) count: a new film
     * or award republishes the actor. Two actors with the same fingerprint
     * are treated as unchanged; an accidental collision on a real change has odds of about
     * 1 in 10^19 per change.
     */
    public static long fingerprint(Actor a) {
        String key = String.join("\u0001",
                Objects.toString(a.getId(), ""), Objects.toString(a.getName(), ""),
                Objects.toString(a.getBirthDate(), ""), Objects.toString(a.getDeathDate(), ""),
                Objects.toString(a.getImdbId(), ""), Objects.toString(a.getSitelinks(), ""),
                Objects.toString(a.getTmdbId(), ""), Objects.toString(a.getKnownFor(), ""),
                Objects.toString(a.getAwards(), ""));
        long hash = 0xcbf29ce484222325L;
        for (byte b : key.getBytes(StandardCharsets.UTF_8)) {
            hash ^= (b & 0xff);
            hash *= 0x100000001b3L;
        }
        return hash;
    }
}
