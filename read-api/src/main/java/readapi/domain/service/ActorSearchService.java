package readapi.domain.service;

import readapi.domain.model.Actor;
import readapi.domain.model.ActorIdPage;
import readapi.domain.model.SearchResult;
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
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Search actors by name (ADR-0050). Cassandra can't answer "name starts with", but the whole
 * index (~83k names) fits in a few MB, so it is held in memory and rebuilt from
 * {@link ActorReadStore#allActors()} by {@link #refresh()}, every 15 minutes by default.
 *
 * Every word of the query must be the start of a word of the name, in any order, ignoring
 * case and accents: "hath", "anne hath" and "hathaway an" all find Anne Hathaway. Results
 * are ranked by notability (Wikipedia sitelinks), then by name.
 *
 * When nothing matches, the same search is retried allowing a typo or two per word
 * (ADR-0054): "hathway" finds Anne Hathaway, and the result is marked approximate.
 */
public class ActorSearchService {

    public static final int MIN_QUERY_LENGTH = 2;

    private static final Pattern NOT_WORD = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern MARKS = Pattern.compile("\\p{M}+");

    private final ActorReadStore store;
    private final Clock clock;
    // ADR-0075: checked on every query, so a removal applies before the next rebuild
    private final Predicate<String> visible;
    private volatile Index index = Index.EMPTY;

    public ActorSearchService(ActorReadStore store, Clock clock) {
        this(store, clock, id -> true);
    }

    public ActorSearchService(ActorReadStore store, Clock clock, Predicate<String> visible) {
        this.store = store;
        this.clock = clock;
        this.visible = visible;
    }

    /** Rebuilds the index from the store; the previous one serves queries until the new one is ready. */
    public void refresh() {
        index = Index.of(store.allActors(), Instant.now(clock));
    }

    /** At most {@code limit} actors matching {@code query}, most notable first; none for a too-short query. */
    public SearchResult search(String query, int limit) {
        SearchResult found = index.search(words(query), limit);
        List<Actor> shown = found.actors().stream().filter(a -> visible.test(a.id())).toList();
        return shown.size() == found.actors().size() ? found : new SearchResult(shown, found.approximate());
    }

    /**
     * Typos tolerated in a query word when nothing matches exactly: none under 4 letters
     * ("ann" would match half the index), one up to 7, two from 8.
     */
    static int maxTypos(String word) {
        return word.length() < 4 ? 0 : word.length() < 8 ? 1 : 2;
    }

    /**
     * The fewest edits (insertion, deletion, substitution, or swapping two neighbours) that
     * turn {@code typed} into the start of {@code word}, so a half-typed misspelling matches
     * too: "hathw" is one edit from "hatha…". Stops early, returning {@code max + 1}, once
     * no alignment can stay within {@code max}.
     */
    static int prefixDistance(String typed, String word, int max) {
        return prefixDistance(typed, word, max, rows(typed, max));
    }

    /**
     * The letters a word contains, as two bit sets: {@code [0]} the letters present, {@code [1]}
     * those present at least twice. Bits are a to z, then digits, then anything else folded into
     * the remaining bits.
     */
    static long[] letters(String word) {
        long once = 0, twice = 0;
        for (int i = 0; i < word.length(); i++) {
            char c = word.charAt(i);
            int bit = c >= 'a' && c <= 'z' ? c - 'a' : c >= '0' && c <= '9' ? 26 + c - '0' : 36 + c % 28;
            long mask = 1L << bit;
            if ((once & mask) != 0) twice |= mask; else once |= mask;
        }
        return new long[]{once, twice};
    }

    /**
     * A lower bound on the edits from {@code typed} to any prefix of {@code word}: each occurrence
     * of a letter that {@code typed} has more often than the whole word must be substituted or
     * deleted. Counted up to twice per letter, which keeps it below the true surplus, and folding
     * letters together only lowers it further. More than the allowed typos rules the word out
     * before any distance is computed.
     */
    static int missingLetters(long[] typed, long[] word) {
        return Long.bitCount(typed[0] & ~word[0]) + Long.bitCount(typed[1] & ~word[1]);
    }

    /** Three rows of the distance table, reusable across words for one {@code typed}. */
    private static int[][] rows(String typed, int max) {
        return new int[3][typed.length() + max + 1];
    }

    private static int prefixDistance(String typed, String word, int max, int[][] rows) {
        // A prefix longer than typed + max letters would need more than max deletions.
        int n = typed.length(), m = Math.min(word.length(), n + max);
        int[] before = rows[0], prev = rows[1], cur = rows[2];
        for (int j = 0; j <= m; j++) prev[j] = j;
        for (int i = 1; i <= n; i++) {
            cur[0] = i;
            int rowMin = cur[0];
            for (int j = 1; j <= m; j++) {
                int cost = typed.charAt(i - 1) == word.charAt(j - 1) ? 0 : 1;
                int d = Math.min(Math.min(prev[j] + 1, cur[j - 1] + 1), prev[j - 1] + cost);
                if (i > 1 && j > 1 && typed.charAt(i - 1) == word.charAt(j - 2) && typed.charAt(i - 2) == word.charAt(j - 1)) {
                    d = Math.min(d, before[j - 2] + 1);
                }
                cur[j] = d;
                rowMin = Math.min(rowMin, d);
            }
            if (rowMin > max) return max + 1;
            int[] t = before; before = prev; prev = cur; cur = t;
        }
        int best = Integer.MAX_VALUE;   // the whole query against any prefix of the word
        for (int j = 0; j <= m; j++) best = Math.min(best, prev[j]);
        return best;
    }

    /**
     * The indexed actor with this id, or null: how pages that only hold ids (the feed,
     * trending) show names (ADR-0051). Always the current name, refreshed with the index.
     */
    public Actor byId(String id) {
        return visible.test(id) ? index.byId.get(id) : null;
    }

    /**
     * The indexed actors who died on {@code day}, most notable first (ADR-0052): the death
     * dates are already in the index, so "on this day" needs no table of its own.
     */
    public List<Actor> diedOn(MonthDay day) {
        return index.byDeathDay.getOrDefault(day, List.of()).stream().filter(a -> visible.test(a.id())).toList();
    }

    /**
     * The indexed actors who died in {@code year}, most notable first ("Remembered in",
     * ADR-0088): a scan of the index in memory, its actors already in rank order.
     */
    public List<Actor> diedIn(int year) {
        return java.util.Arrays.stream(index.actors)
                .filter(a -> a.deathDate() != null && a.deathDate().getYear() == year && visible.test(a.id()))
                .toList();
    }

    /**
     * Page {@code page} (from 0) of every indexed actor's id, {@code size} per page, most
     * notable first (ADR-0073); a page past the end is empty. One index snapshot answers it,
     * so the page and its counts agree. Empty, with a null {@code asOf}, before the first build.
     */
    public ActorIdPage ids(int page, int size) {
        Index current = index;
        int total = current.actors.length;
        long from = (long) page * size;
        List<String> ids = new ArrayList<>();
        for (long i = from; i < Math.min(total, from + size); i++) {
            String id = current.actors[(int) i].id();
            if (visible.test(id)) ids.add(id);
        }
        return new ActorIdPage(ids, page, (total + size - 1) / size, total, current.builtAt);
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
        final int[] runs;       // where each distinct word starts in words, then words.length
        final long[][] runLetters;  // runLetters[r]: the letters of the r-th distinct word ({@link #letters})
        final Instant builtAt;
        final java.util.Map<String, Actor> byId;
        final java.util.Map<MonthDay, List<Actor>> byDeathDay;  // each list in rank order

        private Index(Actor[] actors, String[] words, int[] positions, Instant builtAt) {
            this.actors = actors;
            this.words = words;
            this.positions = positions;
            List<Integer> starts = new ArrayList<>();
            for (int i = 0; i < words.length; i++) if (i == 0 || !words[i].equals(words[i - 1])) starts.add(i);
            starts.add(words.length);
            this.runs = starts.stream().mapToInt(Integer::intValue).toArray();
            this.runLetters = new long[runs.length - 1][];
            for (int r = 0; r < runLetters.length; r++) runLetters[r] = letters(words[runs[r]]);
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

        SearchResult search(List<String> query, int limit) {
            if (query.isEmpty() || String.join("", query).length() < MIN_QUERY_LENGTH) return SearchResult.NONE;
            List<Actor> exact = matching(query, limit, false);
            if (!exact.isEmpty()) return new SearchResult(exact, false);
            List<Actor> close = matching(query, limit, true);
            return close.isEmpty() ? SearchResult.NONE : new SearchResult(close, true);
        }

        /** Actors with a word matching each query word: by prefix, or also within a typo or two. */
        private List<Actor> matching(List<String> query, int limit, boolean fuzzy) {
            BitSet matches = null;
            for (String word : query) {
                BitSet forWord = actorsWithWordStarting(word);
                // Every word, even one that matches exactly: "jonny" starts Jonny Lee Miller, but
                // "jonny depp" means Johnny Depp.
                if (fuzzy) forWord.or(actorsWithWordNear(word));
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

        /**
         * Actors with a word that starts with something within {@link #maxTypos} edits of
         * {@code typed}: a scan of the distinct words, only run when nothing matched exactly.
         */
        private BitSet actorsWithWordNear(String typed) {
            BitSet out = new BitSet(actors.length);
            int max = maxTypos(typed);
            if (max == 0) return out;
            int[][] rows = rows(typed, max);
            long[] typedLetters = letters(typed);
            for (int r = 0; r + 1 < runs.length; r++) {   // each distinct word once
                // Cheap bound first: letters typed more often than the word has them cost edits.
                if (missingLetters(typedLetters, runLetters[r]) > max) continue;
                String word = words[runs[r]];
                if (word.length() >= typed.length() - max && prefixDistance(typed, word, max, rows) <= max) {
                    for (int j = runs[r]; j < runs[r + 1]; j++) out.set(positions[j]);
                }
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
