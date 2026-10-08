# ADR-0052: "On this day" from the read API's in-memory index, not a new table

- **Status:** Accepted
- **Date:** 2026-10-08
- **Deciders:** Mehdi SAOUDI
- **Related:** [ADR-0050](0050-actor-search-and-ui-release-1.md) (the in-memory name index), [ADR-0008](0008-cassandra-query-first-data-model.md) (one table per query), [ADR-0032](0032-wikidata-actor-index.md) (death dates from Wikidata)

## Context

The third UI release adds "On this day": the actors who died on a date, most notable first,
with their age at death and how many years ago. It was planned as a new
`actors_by_death_day` table, mirroring `actors_by_birthday`: Cassandra's way of answering
"by day" is a partition per day (ADR-0008).

But a table would cost more than the page is worth:

- `ActorConsumer` would maintain a second day-keyed table, deleting the stale row when a
  death date or the sitelinks change, as it already does for birthdays.
- **It would start empty.** The producer only publishes changes to the index (ADR-0042),
  so actors already indexed would only reach the table when they next change. Filling it
  would take a backfill or a full republish.

Meanwhile, the read API already holds every indexed actor in memory, death date included:
the search index of ADR-0050, rebuilt from a full scan of `actors` every 15 minutes.

## Decision

- **The search index also groups actors by the month and day of their death**, each day
  in its rank order (most Wikipedia sitelinks first, then name). It's built with the rest
  of the index, so it costs no extra read.
- **`OnThisDayService`** (domain, plain Java) answers from it: the day defaults to today
  (UTC), and each actor comes with their age at death (null without a birth date) and the
  years from the death to this year's date.
- **`GET /api/on-this-day?date=MM-DD&limit=50`** (`limit` 1 to 500) returns `date`,
  `diedThatDay` (before the limit), and the actors.
- **The `/on-this-day` page** has a day picker and a `?date=MM-DD` address that can be
  shared. It marks round anniversaries (every 10th, plus the 25th and 75th). It's linked
  from every page's navigation, which now wraps on narrow screens.

Nothing changes in the pipeline, the schema or the infrastructure.

## Consequences

### Positive

- One read API release: no table, no consumer change, no backfill. Every actor already
  indexed appears on the first day.
- No Cassandra read per request: the page is served from memory.

### Negative

- **Eventually consistent, like search**: a new or corrected death date appears within the
  refresh interval (15 minutes by default). For anniversaries that's irrelevant.
- **The page depends on the search index.** Until its first build after startup (seconds),
  it shows nobody, as search finds nobody.
- Only actors in the index appear: those with a birth date and enough Wikipedia articles
  (ADR-0032), as on every other page.

### Neutral

- If the index ever moves out of the read API (a shared search service, ADR-0050's
  scaling limit), this query moves with it, or becomes the planned table then.

## Alternatives considered

- **An `actors_by_death_day` table written by `ActorConsumer`**: the Cassandra-native
  shape, but a pipeline change, stale-key handling, and a backfill, for data the read API
  already has.
- **Filtering `actors_by_birthday`** across days: the death date is there, but finding
  who died on a date would mean reading all 366 partitions.
- **Adding news to each actor**, as Born Today does: the actors are dead, so their news is
  mostly about anniversaries and tributes. The actor page shows it, one click away.

## Verification

- `OnThisDayServiceTest`:
  - today in UTC, most notable first, unranked last;
  - the living, and those who died another day, are left out;
  - age at death, null without a birth date, and years ago;
  - another day, the limit (with the count before it), the 29th of February and an empty
    day;
  - the previous index serving until a refresh, and nobody before the first build.
- `ApiControllerTest`: the endpoint's JSON and validation, the `/on-this-day` route, and the
  page and script free of inline code and `innerHTML`.
- Rendered in headless Edge with the dev server: the cards, the anniversary marks and an
  empty day, on desktop and at a 375-pixel phone width, with no horizontal scrolling.
- End to end (stage 8): over the next seven dates, well-formed answers with at least one
  actor in the full index, and the page served.
