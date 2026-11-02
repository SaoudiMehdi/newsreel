# ADR-0088: "Remembered in" a year, from the same in-memory index

- **Status:** Accepted
- **Date:** 2026-11-02
- **Deciders:** Mehdi SAOUDI
- **Related:** [ADR-0052](0052-on-this-day-from-the-search-index.md) ("On this day" from the index)

## Context

The ideas council (2026-10-31) planned a "Remembered in 2026" page for the end of the year:
the actors who died that year, most notable first. "On this day" answers by date only, so
the page would need 366 calls. 436 indexed actors had died in 2026 by 2 November.

## Decision

- **`ActorSearchService.diedIn(year)`** scans the in-memory index, already in rank order,
  for the actors whose death date falls in the year; hidden actors are left out, as
  everywhere. A scan of some 74,000 actors in memory costs a few milliseconds.
- **`GET /api/died-in?year=YYYY&limit=500`** (`year` 1800 to 2200, default this year in
  UTC; `limit` 1 to 1000) returns `year`, `diedThatYear` (before the limit) and the actors,
  each shaped like an on-this-day actor.
- Like the rest of the API, it is reached only by the site's server, not from the internet.
- **The site shows only the deaths whose Wikidata date cites a source and is more than a
  week old** (newsreel-web `src/lib/wikidata.ts`): a wrong date would say a living person
  has died. That check stays in the site, which already makes it for "On this day".

Nothing changes in the pipeline, the schema or the infrastructure.
