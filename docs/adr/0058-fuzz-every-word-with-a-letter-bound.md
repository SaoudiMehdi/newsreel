# ADR-0058: Fuzz every query word in the typo pass, behind a letter-count bound

- **Status:** Accepted
- **Date:** 2026-10-09
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0054](0054-typo-tolerant-search.md) (amends it), [ADR-0050](0050-actor-search-and-ui-release-1.md) (the search index)

## Context

ADR-0054 added a typo pass to actor search, run only when the exact search finds nothing.
To keep it cheap, it fuzzed only the query words with no exact match. The senior developer
review found two problems:

- **A typo that is itself a valid prefix is never corrected.** In "jonny depp", "jonny"
  starts Jonny Lee Miller exactly, so it wasn't fuzzed, and Johnny Depp wasn't found.
- **Unusual input is slow.** The pass computes an edit distance against every distinct
  word. On 85,000 generated names, a query that matches nothing ("qqqqzzzz") took about
  43–70 ms of CPU. `/api/search` needs no login and the search box queries as you type,
  so a few clients could keep a core busy.

## Decision

- **In the typo pass, every query word matches by prefix *or* within its allowed typos**,
  even a word that also matches exactly. The exact pass still runs first, unchanged, so a
  query that matches exactly returns the same result as before.
- **A cheap lower bound rules most words out before any edit distance is computed.** Each
  distinct word stores two 64-bit sets: the letters it contains, and those it contains at
  least twice. A letter the query has more often than the candidate word must be
  substituted or deleted. The bound counts those letters, up to twice each: one per
  missing letter, plus one more if the query has a doubled letter the word has fewer than
  two of. When the bound exceeds the allowed typos, the word is skipped.
- **The bound is safe.** For each letter it never exceeds the query's surplus of that
  letter, and every surplus occurrence costs an edit. Letters that share a bit (only
  non-ASCII ones) merge, which only lowers it. A randomised test checks 20,000 pairs:
  whenever the true distance is within the limit, so is the bound.

## Consequences

### Positive

- "jonny depp" finds Johnny Depp; "jonny lee" still finds Jonny Lee Miller exactly.
- Typo searches on 85,000 generated names, after warm-up:

  | Query | ADR-0054 | Now |
  |---|---|---|
  | "hathway" | ~25 ms | ~2–3 ms |
  | "jonny depp" | not found | ~5 ms |
  | "qqqqzzzz" (nothing close) | ~43 ms | ~2 ms |
  | "schwarzeneger" | ~8 ms | ~1 ms |

- Memory: two longs per distinct word, about 1 MB for 70,000 words.

### Negative

- **A query word made of very common letters prunes little.** "anne hathway" takes about
  20 ms on the generated names, which are dense in the letters of "anne". Real names are
  more varied. The pass still only runs when nothing matches exactly.
- Fuzzing words that already match exactly can add close spellings alongside them, for
  example "anna" for "anne". They are still ranked by notability, and only appear when
  the query as a whole had no exact match.

## Alternatives considered

- **Fuzz only words with no exact match** (ADR-0054): cheaper, but it misses exactly the
  typos that happen to be real names.
- **A BK-tree or a trigram index**: sub-linear lookups, but more code and memory. The
  bound already removes most of the cost.
- **Caching recent misses**: it helps repeated queries, not an attacker who varies them.

## Verification

- `ActorSearchServiceTest`:
  - "jonny depp" finds Johnny Depp, marked approximate, while "jonny lee" stays exact;
  - over 20,000 random pairs, the bound never exceeds the limit when the true distance
    is within it;
  - "qqqqzzzz" against "hathaway" is bounded at 4 edits.
- The timings above come from a throwaway test on 85,000 generated names. It isn't
  committed.
