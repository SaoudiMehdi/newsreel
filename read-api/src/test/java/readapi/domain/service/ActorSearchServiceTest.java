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
}
