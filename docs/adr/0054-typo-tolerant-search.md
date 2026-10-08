# ADR-0054: Tolerate typos in actor search, only when nothing matches exactly

- **Status:** Accepted
- **Date:** 2026-10-08
- **Deciders:** Mehdi SAOUDI
- **Related:** [ADR-0050](0050-actor-search-and-ui-release-1.md) (the in-memory search index)

## Context

ADR-0050's search matches word prefixes only, and listed the gap: "hathway" finds nothing.
Names are hard to spell, and a search box that finds nothing for a near miss looks broken.

Typo tolerance has a cost in noise: allowing an edit in every query matches far more
names, and short words most of all ("ann" with one edit matches "an", "anna", "jan"…).
A search engine would rank by edit distance and term frequency. That's a heavy service
for 83k names (ADR-0050 rejected it).

## Decision

- **Exact prefix search first, unchanged.** The typo search runs only when the exact one
  finds **nothing**, so a query that works today returns exactly what it returned before.
- **Within a fixed number of edits.** An edit is an inserted, missing or wrong letter, or
  two neighbours swapped. Words under 4 letters get no typos, words of 4 to 7 letters
  get 1, and longer words get 2.
- **Against the start of each name word**, as the exact search is, so a half-typed
  misspelling still matches: "hathw" is one edit from "hatha…".
- **Each query word must still match a word of the name.** A word that already matches
  exactly isn't fuzzed, so "anne hathway" fuzzes only "hathway".
- **Results keep the usual order** (most notable first) and are flagged:
  `/api/search` returns `"approximate": true`, and the search box says "No exact match.
  Close spellings:" above them.
- **It scans the distinct words in memory.** The distance computation stops as soon as a
  word can't be within the limit, and only compares the first `typed + max` letters. With
  70,000 distinct words, a typo search takes about 25 ms. It needs no extra memory beyond
  a list of where each distinct word starts.

## Consequences

### Positive

- Common misspellings find the actor: "hathway", "penelpe", "schwarzeneger".
- No change for queries that already matched, and none to the API's existing fields.
- No new service, index or table.

### Negative

- **A typo search scans every distinct word.** 25 ms per query is fine behind the search
  box's 180 ms debounce. Millions of names would need a dedicated structure (a BK-tree, or
  a search engine).
- Ranking is by notability, not by closeness. With two close spellings, the more notable
  actor comes first, even if the other is one edit closer.
- Misspellings in the first letters of short words (under 4 letters) still find nothing.

## Alternatives considered

- **Always add close spellings after the exact results**: they would appear under nearly
  every query, mostly as noise.
- **Phonetic matching** (Soundex, Metaphone): built for English surnames. It handles
  "Hathway" but not accents or transposed letters, and it would need a second index.
- **A BK-tree or n-gram index**: faster lookups, but more code and memory for a 25 ms
  problem.
- **A search engine**: rejected in ADR-0050 for the same reasons.

## Verification

- `ActorSearchServiceTest`:
  - a missing letter, a swap, a wrong letter, alongside an exact word, with accents, and
    half-typed, each marked approximate;
  - an exact match is never approximate;
  - short words, too many typos and an unmatched word find nothing;
  - the edit distance itself, and its early stop.
- `ApiControllerTest`: `approximate` false for "hath", true for "hathway", which finds Anne
  Hathaway.
- Timed on 85,000 generated names (70,000 distinct words), after warm-up: 25 ms for
  "hathway", 28 ms for "anne hathway", 8–16 ms when nothing is close; exact searches are
  unchanged (under 1 ms).
