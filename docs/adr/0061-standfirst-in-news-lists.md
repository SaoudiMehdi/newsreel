# ADR-0061: Copy a short standfirst into the news list tables

- **Status:** Accepted
- **Date:** 2026-10-09
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0036](0036-feedpoller-and-newsmatcher.md) (NewsMatcher), [ADR-0051](0051-latest-news-feed-and-trending.md) (`news_by_day`), [ADR-0008](0008-cassandra-query-first-data-model.md) (one table per query)

## Context

Every matched article's summary is parsed from its feed (up to 1,000 characters) and stored
in `news`. But the two tables that serve lists, `news_by_actor` (an actor's timeline) and
`news_by_day` (the feed), only hold the headline. So the API's lists returned headlines
alone, and no page showed a summary.

The front-end review called this out:
- a headline-only feed "reads like a log";
- a news card needs a two-line standfirst;
- the privacy page already said the site shows "a short summary".

Reading `news` for each article in a page would cost one read per article, against the
query-first model (ADR-0008).

## Decision

- **`NewsMatcher` writes a standfirst into both list tables**, as a new `summary` column.
  `TableCreator` adds the column to existing tables.
- **The standfirst is at most 240 characters:** the summary, trimmed, cut at the last word
  that fits and ended with "…". A single word longer than half the limit is cut inside it.
  The full summary stays in `news`, and `/api/news/{id}` returns it.
- **The API returns it** as `summary` in every news list item, from `/api/news` and
  `/api/actors/{id}/news`, or `null`. The feed page shows it under the headline, as text.

## Consequences

### Positive

- Feed cards and actor timelines get a standfirst at no extra read.
- The privacy page's "a short summary" is true again.

### Negative

- **A third copy of part of each summary**, in two more tables. At a few dozen matched
  articles a day, that's a few KB a day.
- **Rows written before this have no summary.** No install outside CI exists, so there's
  nothing to backfill. If needed, replaying `NewsTopic` (README, "Reprocessing") rewrites
  the last 7 days.

## Alternatives considered

- **Read `news` per article when listing**: one more read per item, 20 per page.
- **Copy the full summary**: up to 1,000 characters per row, and longer than a card shows.
- **Shorten in the read API**: the same storage as the full copy, for a cut the writer can
  make once.

## Verification

- **`NewsMatcherStandfirstTest`:**
  - a short summary is kept whole;
  - a long one is cut at a word, within 240 characters, ending with "…";
  - one very long word is cut inside;
  - a blank summary gives none.
- **`ApiControllerTest`:** `summary` in `/api/news` and in an actor's news, and `null` when
  absent.
- **End to end (stage 8):** at least one of the 20 latest articles in `/api/news` has a
  summary.
