package matcher;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Actor names → actor ids (Wikidata ids, ADR-0046), for matching article text (ADR-0033).
 * Thread-safe: it's updated from ActorTopic while NewsMatcher matches articles.
 *
 * Matching looks up every run of 2..{@link #MAX_NAME_TOKENS} consecutive tokens of the
 * text, so the cost grows with the article's length, not the number of names (about 79k).
 * ADR-0033 flagged one regex per name as too slow beyond a few thousand names.
 *
 * Single-word names ("Zendaya", "Madonna") are not indexed in v1: the spike's only false
 * positive was one. Two actors with the same name both match; {@link RoleClassifier} keeps
 * the better-known one, using the Wikipedia sitelinks stored here (ADR-0039).
 */
public final class NameIndex {

    static final int MAX_NAME_TOKENS = 6;

    private final Map<String, Set<String>> idsByName = new ConcurrentHashMap<>();
    private final Map<String, String> nameById = new ConcurrentHashMap<>();
    private final Map<String, Integer> sitelinksById = new ConcurrentHashMap<>();

    /**
     * Adds or updates an actor. A renamed actor is removed from its old name.
     *
     * @return false if the name can't be matched (one word, or longer than {@link #MAX_NAME_TOKENS})
     */
    public boolean put(String idActor, String name) {
        return put(idActor, name, 0);
    }

    /**
     * Adds or updates an actor with its Wikipedia sitelink count, used to rank namesakes.
     *
     * @return false if the name can't be matched (one word, or longer than {@link #MAX_NAME_TOKENS})
     */
    public boolean put(String idActor, String name, int sitelinks) {
        List<String> tokens = Tokens.ofName(name);
        String key = Tokens.key(tokens);
        String previous = nameById.get(idActor);
        if (previous != null && !previous.equals(key)) {
            remove(idActor, previous);
        }
        if (tokens.size() < 2 || tokens.size() > MAX_NAME_TOKENS) {
            nameById.remove(idActor);
            sitelinksById.remove(idActor);
            return false;
        }
        idsByName.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet()).add(idActor);
        nameById.put(idActor, key);
        sitelinksById.put(idActor, sitelinks);
        return true;
    }

    /** Removes an actor, e.g. on a tombstone in the compacted ActorTopic. */
    public void remove(String idActor) {
        String key = nameById.remove(idActor);
        sitelinksById.remove(idActor);
        if (key != null) remove(idActor, key);
    }

    public int size() {
        return nameById.size();
    }

    /** @return the indexed name key of an actor (tokens joined by spaces), or null */
    public String nameKey(String idActor) {
        return nameById.get(idActor);
    }

    /** @return the actor's Wikipedia sitelink count, 0 if unknown */
    public int sitelinks(String idActor) {
        return sitelinksById.getOrDefault(idActor, 0);
    }

    /**
     * @return the ids of every indexed actor whose full name appears in the text. Read left to
     * right, the longest name at each position wins and its words aren't read again: "Francis
     * Ford Coppola" is one person, not also "Francis Ford" (ADR-0084).
     */
    public Set<String> match(String text) {
        List<String> tokens = Tokens.ofText(text);
        Set<String> found = new LinkedHashSet<>();
        int start = 0;
        while (start < tokens.size()) {
            int maxEnd = Math.min(tokens.size(), start + MAX_NAME_TOKENS);
            Set<String> longest = null;
            int longestEnd = start;
            for (int end = start + 2; end <= maxEnd; end++) {
                Set<String> ids = idsByName.get(Tokens.key(tokens.subList(start, end)));
                if (ids != null) {
                    longest = ids;
                    longestEnd = end;
                }
            }
            if (longest != null) {
                found.addAll(longest);
                start = longestEnd;
            } else {
                start++;
            }
        }
        return found;
    }

    private void remove(String idActor, String key) {
        idsByName.computeIfPresent(key, (k, ids) -> {
            ids.remove(idActor);
            return ids.isEmpty() ? null : ids;
        });
    }
}
