# ADR-0032: Build the actor index and birthdays from Wikidata

- **Status:** Proposed — **not implemented**
- **Date:** 2026-09-28
- **Deciders:** Mehdi SAOUDI
- **Supersedes (on implementation):** [ADR-0027](0027-tmdb-as-sole-data-provider.md) (as the source of actors and birthdays), [ADR-0011](0011-api-key-pool-rotation.md), [ADR-0012](0012-csv-local-cache-tier.md)
- **Related:** [ADR-0002](0002-kappa-architecture.md), [ADR-0004](0004-topic-per-entity-keyed-by-id.md), [ADR-0008](0008-cassandra-query-first-data-model.md), [ADR-0033](0033-news-first-rss-ingestion.md)

## Context

The system needs two things from an actor source:

1. **Who was born today**, with a day-precision birth date.
2. **A list of notable actors' names** for [ADR-0033](0033-news-first-rss-ingestion.md)
   to match news articles against.

The current source, `imdb8.p.rapidapi.com`, is an unofficial reseller that is queried once
per actor. [ADR-0027](0027-tmdb-as-sole-data-provider.md) proposed replacing it with TMDB:
take the people from `/person/popular`, call `/person/{id}` (and related endpoints) for each
of them every week, and store the results as a local index.

A data-source spike on 2026-09-28 (see **Notes**) tested this and found two problems with
that plan:

- **TMDB `popularity` measures what's trending, not notability.** Of 266 actors born on
  28 September, only 7 were in TMDB's top 5,000 by popularity; Marcello Mastroianni and
  J. T. Walsh were not. Only 558 of 4.95 million TMDB people have a popularity of 5 or
  more. An index chosen by popularity would churn every week and leave out established
  actors.
- **Wikidata already answers the birthday question directly.** One SPARQL query
  (occupation actor, film actor or TV actor; day-precision `P569`; at least 5 Wikipedia
  sitelinks) returned the 266 actors born that day in 24 s. It needed no API key and no
  crawl. 96% had an IMDb id (`P345`) and 86% a TMDB id (`P4985`).

Wikidata is CC0-licensed, so the data can be used and stored without restriction. The
IMDb non-commercial datasets were ruled out in ADR-0027 and still are: `name.basics` only
has `birthYear`.

## Decision

**Build the actor index from Wikidata.** A scheduled `IndexSync` job publishes one record
per actor to the compacted `ActorTopic`. `ActorConsumer` projects those records into
Cassandra, including a birthday-keyed table, so "born today" is a local query.

**Selection:**
- Humans (`P31 = Q5`) with an occupation (`P106`) of actor (`Q33999`), film actor
  (`Q10800557`) or television actor (`Q10798782`).
- A day-precision birth date (`P569` with `timePrecision = 11`).
- At least `index.minSitelinks` Wikipedia sitelinks (config, default `5`). The sitelink
  count is the notability measure. It's stable, and raising or lowering it is how the
  index grows or shrinks.
- An IMDb id (`P345`). It stays the primary key (`idActor`), as in ADR-0027, so existing
  `nm…`-keyed data remains valid. The 4% without one are skipped.

**Record** (`ActorTopic`, key = IMDb `nm…` id): `idActor`, `wikidataId`, `name` (English
label), `birthDate`, `deathDate` (optional), `sitelinks`, `tmdbId` (optional, kept for
later enrichment). Aliases are **not** included in v1: they widen name matching in ADR-0033
and bring in false positives.

**Topic:** `ActorTopic` becomes compacted (`cleanup.policy=compact`). Kafka then holds the
current version of every actor, and a replay rebuilds the Cassandra projection. This is
what [ADR-0002](0002-kappa-architecture.md)'s single path implies, now applied to reference
data too.

**Refresh:** `IndexSync` runs daily. Records are upserts, so a re-run is idempotent. It
publishes every actor on each run; there's no change detection, because a full run is only
tens of thousands of small records.

**Schema** (query-first, all-`text` per [ADR-0008](0008-cassandra-query-first-data-model.md)):
- `actors`: extended with `wikidataId`, `deathDate`, `sitelinks`, `tmdbId`.
- New `actors_by_birthday`: `PRIMARY KEY ((monthDay), sitelinks, idActor)`, with
  `sitelinks` clustering descending. `monthDay` is `"MM-DD"`. "Born today, most notable
  first" is then one single-partition read. **`sitelinks` is an `int` here**, the one
  exception to ADR-0008's all-`text` rule: as text, `"10"` would sort before `"5"`, which
  breaks the ordering this table exists for.

**Politeness:** a descriptive `User-Agent`, as Wikidata's query-service policy requires;
queries sequential, never parallel; back off on HTTP 429.

**TMDB is not used in v1.** `tmdbId` is kept on the record so TMDB can be added later for
photos, biographies and credits, as an optional enrichment step, not as the source of truth.

**Retired on implementation:** the `api.actor.*` / `api.movie.*` imdb8 clients,
`ActorBornTodayClient` and `actors.max` ([ADR-0027](0027-tmdb-as-sole-data-provider.md)),
API-key rotation ([ADR-0011](0011-api-key-pool-rotation.md)), and the CSV cache tier
([ADR-0012](0012-csv-local-cache-tier.md)).

## Consequences

### Positive

- **"Born today" costs zero API calls a day**, because it's a read from Cassandra.
- **No API key, no quota, no crawl.** The whole index comes from a few queries rather than
  tens of thousands of requests.
- **The index size is one config value** (`index.minSitelinks`), and it measures lasting
  notability rather than this week's trends.
- **CC0 data**: no attribution or non-commercial clause limits what can be stored or shown.
- **Kafka is the source of truth for reference data too.** Cassandra can be dropped and
  rebuilt from `ActorTopic`.

### Negative

- **Coverage follows Wikipedia's notability and biases.** Actors notable mainly in
  languages or regions with thin Wikipedia coverage are under-represented, and actors with
  only a birth year are excluded.
- **Data quality is community-maintained.** A wrong birth date on Wikidata is shown as-is;
  there's no second source to check it against.
- **The full-index query is unproven.** The spike measured a *single day's* query (24 s, 266
  rows). Whether one query covering all ~100k actors stays under the service's 60 s timeout
  hasn't been tested. The fallback is to split the query by birth month (12 queries).
  Beyond that scale, the Wikidata JSON dump is the bulk path. It's large, and it isn't
  needed at the current size.
- **No photos, biographies or filmographies** until the optional TMDB enrichment exists.
  Filmographies are a regression: the `actorMovies` / `movies` tables currently filled from
  imdb8 won't be refreshed by this source. Getting that data back is left to a separate
  decision (TMDB credits, or IMDb's `title.*` datasets).
- **English labels only**, so matching (ADR-0033) misses articles that use a different
  form of the name.

### Neutral

- `idActor` keeps its IMDb `nm…` form, so the Cassandra keys don't change.
- `ActorTopic` keeps its name; only its cleanup policy and record shape change. The record
  shape lives in `imdb-common` ([ADR-0031](0031-shared-module-owns-wire-codec.md)), so the
  producer and consumer change together, and the golden wire-format test covers it.

## Alternatives considered

### TMDB as the source ([ADR-0027](0027-tmdb-as-sole-data-provider.md))

It has day-precision birthdays and a documented API. Rejected as the *source of truth*:
ranking by trending popularity would miss established actors (spike: 7 of 266), it needs a
full crawl because TMDB has no "born on" query, and it needs an API key. It stays available
as an optional enrichment step, via `tmdbId`.

### Query Wikidata only for today's birthdays, with no stored index

One query a day would be the simplest possible design. Rejected because
[ADR-0033](0033-news-first-rss-ingestion.md) needs *every* notable actor's name at all
times to match incoming news, not only today's.

### IMDb non-commercial datasets

Bulk and authoritative, but `name.basics` only has `birthYear`, so it can't answer "born
today" at all. Still the natural source for titles and ratings, if that data is brought back
later.

### Wikidata JSON dump instead of SPARQL

It's the scalable bulk path, with no query timeouts, but it's a download of tens of
gigabytes. That's more than the current index size needs; it becomes relevant only if the
index grows well past what SPARQL can return.

## Verification

- `IndexSync` publishes to `ActorTopic`, and `kafka-configs --describe` shows
  `cleanup.policy=compact`.
- `SELECT * FROM actors_by_birthday WHERE monthDay = 'MM-DD'` returns today's actors, most
  notable first, with no external call.
- No class in `kafka-producer` references `imdb8.p.rapidapi.com`, and there's no CSV under
  `src/main/resources/{actor,movie,movie_actor}/`.
- Running `IndexSync` twice produces no duplicate rows (upserts keyed by `idActor`).

## Notes

**Spike evidence, 2026-09-28** (throwaway code, not in the repository):

| Measure | Result |
|---|---|
| Wikidata, actors born 09-28 (day precision, ≥5 sitelinks) | 266 in 24 s, one query, no key |
| … with IMDb id / TMDB id / alive | 255 / 230 / 172 |
| TMDB daily person export | 4,950,224 people, 78 MB gzip, parsed in 22 s |
| TMDB people with popularity ≥1 / ≥5 / ≥10 / ≥20 | 56,796 / 558 / 93 / 8 |
| TMDB popularity of the 5,000th person | 2.34 |
| Born-today actors inside TMDB's top 5,000 | 7 of 266 |

Wikidata query-service limits, at the time of writing: 60 s timeout per query, about 60 s
of processing time per minute per client, a handful of concurrent queries per IP.
