# ADR-0063: Trending movement and sparklines, and related actors, from news_by_day

- **Status:** Accepted
- **Date:** 2026-10-09
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0051](0051-latest-news-feed-and-trending.md) (`news_by_day` and trending), [ADR-0055](0055-trending-favours-recent-and-unusual-news.md) (the trending score)

## Context

The front-end review's design direction calls for two things trending didn't support:
- **a "box-office chart"**: a rank, its movement since yesterday (▲3, "new"), and a 7-day
  sparkline per actor;
- **an "also in the news with" row** on actor pages.

`/api/trending` returned only counts and a score, and nothing listed related actors. But
`news_by_day` already holds what's needed: every article, with the ids of every actor it
names (ADR-0051).

## Decision

- **Trending reads each day once**, for today's window plus one day and the 28-day
  baseline: one more partition than before, still cached for 10 minutes.
- **Movement:** the same score (ADR-0055) is computed for the window ending a day earlier,
  with decay measured from then, and every actor in it is ranked. Each trending actor gets
  `previousRank`, or `null` if they weren't in yesterday's ranking. `rank` is now explicit
  in the response, starting at 1.
- **Sparkline:** each trending actor gets `daily`, the number of articles naming them on
  each day of the window, oldest first.
- **Related actors:** `GET /api/actors/{id}/related?limit=8` (limit 1–20) returns the actors
  named in the same articles as this one over the last 30 days, most articles together
  first. The co-mention counts are built for every actor at once from `news_by_day` (30
  reads) and cached for 10 minutes. Names and descriptions come from the search index, as
  for trending.
- Today's ranking is unchanged: the same window, baseline and score.

## Consequences

### Positive

- The front end can draw a chart with movement and sparklines, and a related-actors row,
  from two calls.
- No new table and no pipeline change.

### Negative

- **Trending reads 36 partitions instead of 35, and computes the score twice**, once per
  cache refresh.
- **Related actors reads 30 partitions** per refresh and holds every pair's count in memory.
  At a few dozen articles a day, naming a few actors each, that's a few thousand pairs.
- **Co-mention isn't relatedness.** Two actors in one festival line-up count as related.
  With many articles the strongest pairs are real (co-stars, couples, feuds), but a single
  shared article is weak evidence.

## Alternatives considered

- **A table of co-mentions written by NewsMatcher**: precise and cheap to read, but a
  pipeline change and a backfill for what a cached scan does already.
- **Movement from yesterday's cached list**: lost on restart, and wrong after a quiet hour.
  Recomputing from stored days is exact.
- **Related by shared films**: there's no filmography data (ADR-0037).

## Verification

- **`NewsFeedServiceTest`:**
  - the 7-day counts, oldest first, with the right days;
  - a newcomer with no previous rank, and a former leader's previous rank;
  - related actors ordered by articles together, in either role, the 30-day window, the
    limit, an actor never named with anyone, and the cache (one build for everyone).
- **`ApiControllerTest`:**
  - trending returns `rank`, `previousRank` and a 7-value `daily`;
  - `/related` returns names and descriptions from the index, or a null name for an actor
    not indexed, and validates the id and limit.
- Today's ranking unchanged: the existing trending tests pass as they were.
