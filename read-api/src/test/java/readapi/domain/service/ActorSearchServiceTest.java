package readapi.domain.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import readapi.domain.model.Actor;
import readapi.domain.port.InMemoryActorReadStore;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-0050: prefix search over every name, accent- and case-insensitive, most notable first. */
class ActorSearchServiceTest {

    private final InMemoryActorReadStore store = new InMemoryActorReadStore();
    private final ActorSearchService search = new ActorSearchService(store,
            Clock.fixed(Instant.parse("2026-10-08T06:00:00Z"), ZoneOffset.UTC));

    private void actor(String id, String name, Integer sitelinks) {
        store.actors.put(id, new Actor(id, name, LocalDate.of(1980, 1, 1), null, sitelinks, null, null));
    }

    @BeforeEach
    void index() {
        actor("Q1", "Anne Hathaway", 120);
        actor("Q2", "Anne Bancroft", 90);
        actor("Q3", "Penélope Cruz", 110);
        actor("Q4", "Annette Bening", 80);
        actor("Q5", "J. T. Walsh", 30);
        actor("Q6", "Ann Unranked", null);
        search.refresh();
    }

    private List<String> ids(String query) {
        return search.search(query, 10).actors().stream().map(Actor::id).toList();
    }

    @Test
    void aPrefixOfAnyWordMatches() {
        assertEquals(List.of("Q1"), ids("hath"));
        assertEquals(List.of("Q1"), ids("hathaway"));
        assertEquals(List.of("Q5"), ids("walsh"));
    }

    @Test
    void mostNotableFirstAndUnrankedLast() {
        // "ann" starts Anne (Q1 120, Q2 90), Annette (Q4 80) and Ann (Q6, no sitelinks).
        assertEquals(List.of("Q1", "Q2", "Q4", "Q6"), ids("ann"));
    }

    @Test
    void everyWordMustMatchInAnyOrder() {
        assertEquals(List.of("Q1"), ids("anne hath"));
        assertEquals(List.of("Q1"), ids("hathaway an"));
        assertEquals(List.of(), ids("anne cruz"));
    }

    @Test
    void caseAccentsAndPunctuationAreIgnored() {
        assertEquals(List.of("Q3"), ids("PENELOPE"));
        assertEquals(List.of("Q3"), ids("pénél"));
        assertEquals(List.of("Q5"), ids("j.t. walsh"));
    }

    @Test
    void tooShortOrEmptyFindsNothing() {
        assertEquals(List.of(), ids("a"));
        assertEquals(List.of(), ids("   "));
        assertEquals(List.of(), ids(null));
        assertEquals(List.of(), ids("zz"));
    }

    @Test
    void theLimitApplies() {
        assertEquals(2, search.search("ann", 2).actors().size());
    }

    @Test
    void emptyUntilTheFirstRefreshThenReplaced() {
        ActorSearchService fresh = new ActorSearchService(store, Clock.systemUTC());
        assertEquals(0, fresh.size());
        assertNull(fresh.refreshedAt());
        assertEquals(List.of(), fresh.search("anne", 5).actors());

        fresh.refresh();
        assertEquals(6, fresh.size());
        assertTrue(fresh.refreshedAt() != null);

        store.actors.remove("Q1");
        fresh.refresh();
        // Anne Hathaway is gone; "anne" still starts Anne Bancroft and Annette Bening.
        assertEquals(List.of("Q2", "Q4"), fresh.search("anne", 5).actors().stream().map(Actor::id).toList());
    }

    @Test
    void aTypoFindsCloseSpellingsOnlyWhenNothingMatchesExactly() {
        assertEquals(List.of("Q1"), ids("hathway"), "a missing letter");
        assertEquals(List.of("Q1"), ids("hathawya"), "two letters swapped");
        assertEquals(List.of("Q1"), ids("hatgaway"), "a wrong letter");
        assertEquals(List.of("Q1"), ids("anne hathway"), "with an exact word");
        assertEquals(List.of("Q3"), ids("penelpe"), "accents still ignored");
        assertEquals(List.of("Q1"), ids("hathw"), "a half-typed misspelling matches the start of a word");
        assertTrue(search.search("hathway", 10).approximate());
        assertFalse(search.search("hath", 10).approximate(), "an exact match is never approximate");
    }

    @Test
    void shortWordsAndFarSpellingsFindNothing() {
        assertEquals(List.of(), ids("anx"), "no typos under 4 letters");
        assertEquals(List.of(), ids("hthwy"), "too many typos for 5 letters");
        assertEquals(List.of(), ids("anne cruzz hathaway"), "every word must match");
        assertFalse(search.search("zzzz", 10).approximate());
    }

    @Test
    void aTypoThatIsAlsoAValidPrefixIsStillCorrected() {
        actor("Q7", "Jonny Lee Miller", 60);
        actor("Q8", "Johnny Depp", 150);
        search.refresh();
        // "jonny" starts Jonny Lee Miller exactly, but no Jonny is a Depp: the typo pass finds Johnny Depp.
        assertEquals(List.of("Q8"), ids("jonny depp"));
        assertTrue(search.search("jonny depp", 10).approximate());
        assertEquals(List.of("Q7"), ids("jonny lee"), "an exact match still wins");
    }

    @Test
    void theLetterBoundNeverRulesOutAWordWithinTheLimit() {
        // The pre-filter must be a true lower bound, or it would silently lose results.
        java.util.Random random = new java.util.Random(42);
        String alphabet = "abcdehilmnorstuy";
        int checked = 0;
        for (int i = 0; i < 20_000; i++) {
            String typed = randomWord(random, alphabet, 4 + random.nextInt(6));
            String word = random.nextBoolean() ? mutate(random, alphabet, typed) : randomWord(random, alphabet, 3 + random.nextInt(9));
            int max = ActorSearchService.maxTypos(typed);
            if (ActorSearchService.prefixDistance(typed, word, max) <= max) {
                checked++;
                int bound = ActorSearchService.missingLetters(ActorSearchService.letters(typed), ActorSearchService.letters(word));
                assertTrue(bound <= max, typed + " -> " + word + ": bound " + bound);
            }
        }
        assertTrue(checked > 1000, "enough matching pairs were checked: " + checked);
        // And it does prune: a word sharing no letter with "qqqqzzzz" is 4 edits away at least.
        assertEquals(4, ActorSearchService.missingLetters(ActorSearchService.letters("qqqqzzzz"), ActorSearchService.letters("hathaway")));
    }

    private static String randomWord(java.util.Random random, String alphabet, int length) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < length; i++) s.append(alphabet.charAt(random.nextInt(alphabet.length())));
        return s.toString();
    }

    /** Up to two random edits, then maybe a longer word around it. */
    private static String mutate(java.util.Random random, String alphabet, String typed) {
        StringBuilder s = new StringBuilder(typed);
        for (int e = random.nextInt(3); e > 0 && s.length() > 1; e--) {
            int at = random.nextInt(s.length());
            switch (random.nextInt(4)) {
                case 0 -> s.setCharAt(at, alphabet.charAt(random.nextInt(alphabet.length())));
                case 1 -> s.deleteCharAt(at);
                case 2 -> s.insert(at, alphabet.charAt(random.nextInt(alphabet.length())));
                default -> { if (at + 1 < s.length()) { char c = s.charAt(at); s.setCharAt(at, s.charAt(at + 1)); s.setCharAt(at + 1, c); } }
            }
        }
        return s + (random.nextBoolean() ? randomWord(random, alphabet, random.nextInt(4)) : "");
    }

    @Test
    void prefixDistance() {
        assertEquals(0, ActorSearchService.prefixDistance("hath", "hathaway", 2));
        assertEquals(1, ActorSearchService.prefixDistance("hathway", "hathaway", 2));
        assertEquals(1, ActorSearchService.prefixDistance("hathawya", "hathaway", 2), "a swap is one edit");
        assertEquals(1, ActorSearchService.prefixDistance("schwarzeneger", "schwarzenegger", 2), "a doubled letter typed once");
        assertEquals(3, ActorSearchService.prefixDistance("xxxxxx", "hathaway", 2), "stops at max + 1");
        assertEquals(0, ActorSearchService.maxTypos("ann"));
        assertEquals(1, ActorSearchService.maxTypos("hathway"));
        assertEquals(2, ActorSearchService.maxTypos("hathaways"));
    }

    @Test
    void wordsAreLowerCaseWithoutAccents() {
        assertEquals(List.of("penelope", "cruz"), ActorSearchService.words("Penélope  Cruz!"));
        assertEquals(List.of("j", "t", "walsh"), ActorSearchService.words("J.T. Walsh"));
    }

    @Test
    void everyIdInPagesMostNotableFirst() {
        // ADR-0073: the sitemap's list. 6 actors in pages of 4: two pages.
        var first = search.ids(0, 4);
        assertEquals(List.of("Q1", "Q3", "Q2", "Q4"), first.ids());
        assertEquals(2, first.pages());
        assertEquals(6, first.total());
        assertEquals(Instant.parse("2026-10-08T06:00:00Z"), first.asOf());
        assertEquals(List.of("Q5", "Q6"), search.ids(1, 4).ids());
        // Past the end: empty, not an error.
        assertEquals(List.of(), search.ids(2, 4).ids());
        assertEquals(List.of(), search.ids(1_000_000, 10_000).ids());
    }

    @Test
    void noIdsBeforeTheFirstBuild() {
        var fresh = new ActorSearchService(store, Clock.systemUTC()).ids(0, 4);
        assertEquals(List.of(), fresh.ids());
        assertEquals(0, fresh.pages());
        assertNull(fresh.asOf());
    }

    @Test
    void aHiddenActorIsGoneFromEveryAnswerBeforeTheNextRebuild() {
        // ADR-0075: the visibility rule is checked on every query, not at the next refresh
        java.util.Set<String> hidden = new java.util.HashSet<>();
        ActorSearchService shown = new ActorSearchService(store, Clock.systemUTC(), id -> !hidden.contains(id));
        shown.refresh();
        hidden.add("Q1");
        assertEquals(List.of("Q2", "Q4", "Q6"), shown.search("ann", 10).actors().stream().map(Actor::id).toList());
        assertNull(shown.byId("Q1"));
        assertFalse(shown.ids(0, 10).ids().contains("Q1"));
    }
}
