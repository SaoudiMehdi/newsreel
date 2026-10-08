package readapi.domain.service;

import readapi.domain.model.Actor;
import readapi.domain.port.ActorReadStore;

import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.time.MonthDay;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Search actors by name (ADR-0050). Cassandra can't answer "name starts with", but the whole
 * index (~83k names) fits in a few MB, so it is held in memory and rebuilt from
 * {@link ActorReadStore#allActors()} by {@link #refresh()}, every 15 minutes by default.
 *
 * Every word of the query must be the start of a word of the name, in any order, ignoring
 * case and accents: "hath", "anne hath" and "hathaway an" all find Anne Hathaway. Results
 * are ranked by notability (Wikipedia sitelinks), then by name.
 */
public class ActorSearchService {

    public static final int MIN_QUERY_LENGTH = 2;

    private static final Pattern NOT_WORD = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern MARKS = Pattern.compile("\\p{M}+");

    private final ActorReadStore store;
    private final Clock clock;
    private volatile Index index = Index.EMPTY;

    public ActorSearchService(ActorReadStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    /** Rebuilds the index from the store; the previous one serves queries until the new one is ready. */
    public void refresh() {
        index = Index.of(store.allActors(), Instant.now(clock));
    }

    /** At most {@code limit} actors matching {@code query}, most notable first; none for a too-short query. */
    public List<Actor> search(String query, int limit) {
        return index.search(words(query), limit);
    }

    /**
     * The indexed actor with this id, or null: how pages that only hold ids (the feed,
     * trending) show names (ADR-0051). Always the current name, refreshed with the index.
     */
    public Actor byId(String id) {
        return index.byId.get(id);
    }

    /**
     * The indexed actors who died on {@code day}, most notable first (ADR-0052): the death
     * dates are already in the index, so "on this day" needs no table of its own.
     */
    public List<Actor> diedOn(MonthDay day) {
        return index.byDeathDay.getOrDefault(day, List.of());
    }

    /** How many actors the index holds; 0 until the first refresh. */
    public int size() {
        return index.actors.length;
    }

    /** When the index was last built, or null before the first refresh. */
    public Instant refreshedAt() {
        return index.builtAt;
    }

    /** Lower case, accents removed, split on anything that isn't a letter or digit. */
    static List<String> words(String text) {
        if (text == null) return List.of();
        String plain = MARKS.matcher(Normalizer.normalize(text, Normalizer.Form.NFD)).replaceAll("").toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String w : NOT_WORD.split(plain)) if (!w.isEmpty()) out.add(w);
        return out;
    }

    /** Immutable: actors in rank order, and a sorted (word, actor position) table for prefix lookups. */
    private static final class Index {

        static final Index EMPTY = new Index(new Actor[0], new String[0], new int[0], null);

        final Actor[] actors;
        final String[] words;   // sorted
        final int[] positions;  // positions[i] = the actor that words[i] belongs to
        final Instant builtAt;
        final java.util.Map<String, Actor> byId;
        final java.util.Map<MonthDay, List<Actor>> byDeathDay;  // each list in rank order

        private Index(Actor[] actors, String[] words, int[] positions, Instant builtAt) {
            this.actors = actors;
            this.words = words;
            this.positions = positions;
            this.builtAt = builtAt;
            java.util.Map<String, Actor> ids = new java.util.HashMap<>(actors.length * 2);
            for (Actor a : actors) ids.put(a.id(), a);
            this.byId = ids;
            java.util.Map<MonthDay, List<Actor>> deaths = new java.util.HashMap<>();
            for (Actor a : actors) {
                if (a.deathDate() != null) deaths.computeIfAbsent(MonthDay.from(a.deathDate()), d -> new ArrayList<>()).add(a);
            }
            this.byDeathDay = deaths;
        }

        static Index of(List<Actor> all, Instant builtAt) {
            Actor[] ranked = all.stream()
                    .sorted(Comparator.comparing((Actor a) -> a.sitelinks() == null ? 0 : a.sitelinks()).reversed()
                            .thenComparing(Actor::name))
                    .toArray(Actor[]::new);
            record Entry(String word, int position) {}
            List<Entry> entries = new ArrayList<>(ranked.length * 3);
            for (int i = 0; i < ranked.length; i++) {
                for (String w : words(ranked[i].name())) entries.add(new Entry(w, i));
            }
            entries.sort(Comparator.comparing(Entry::word));
            String[] words = new String[entries.size()];
            int[] positions = new int[entries.size()];
            for (int i = 0; i < words.length; i++) {
                words[i] = entries.get(i).word();
                positions[i] = entries.get(i).position();
            }
            return new Index(ranked, words, positions, builtAt);
        }

        List<Actor> search(List<String> query, int limit) {
            if (query.isEmpty() || String.join("", query).length() < MIN_QUERY_LENGTH) return List.of();
            BitSet matches = null;
            for (String prefix : query) {
                BitSet forWord = actorsWithWordStarting(prefix);
                if (matches == null) matches = forWord; else matches.and(forWord);
                if (matches.isEmpty()) return List.of();
            }
            // Positions are in rank order, so the lowest set bits are the most notable actors.
            List<Actor> out = new ArrayList<>(limit);
            for (int i = matches.nextSetBit(0); i >= 0 && out.size() < limit; i = matches.nextSetBit(i + 1)) {
                out.add(actors[i]);
            }
            return out;
        }

        private BitSet actorsWithWordStarting(String prefix) {
            BitSet out = new BitSet(actors.length);
            int from = lowerBound(prefix);
            for (int i = from; i < words.length && words[i].startsWith(prefix); i++) out.set(positions[i]);
            return out;
        }

        /** First index whose word is >= {@code key}. */
        private int lowerBound(String key) {
            int i = Arrays.binarySearch(words, key);
            if (i < 0) return -i - 1;
            while (i > 0 && words[i - 1].equals(key)) i--;
            return i;
        }
    }
}
