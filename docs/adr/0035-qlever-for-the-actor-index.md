# ADR-0035: Query the actor index through QLever

- **Status:** Accepted
- **Date:** 2026-09-30
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0032](0032-wikidata-actor-index.md) (implemented and amended by this record), [ADR-0002](0002-kappa-architecture.md), [ADR-0008](0008-cassandra-query-first-data-model.md), [ADR-0031](0031-shared-module-owns-wire-codec.md), [ADR-0034](0034-docker-compose-kraft-java21.md)

## Context

[ADR-0032](0032-wikidata-actor-index.md) decided to build the actor index from Wikidata
with SPARQL, using Wikidata's own query service. It flagged one thing as unproven: whether
a query covering every actor fits within that service's 60-second limit. Its fallback was
to split the query into 12, one per birth month.

Both were measured on 2026-09-30 against the official service, using the index query
(actor occupations, IMDb id, day-precision birth date, at least 5 sitelinks):

| Query | Result |
|---|---|
| Whole index, one query | Timed out at 61 s. **HTTP 200**, but the body stopped after 9,264 rows, with a Java stack trace appended |
| One birth month (January) | Timed out at 71 s. **HTTP 200**, cut off after 2,876 rows |

Splitting by month doesn't help. The cost is joining every actor to its full birth-date
statement, to check the precision, and the month filter doesn't reduce that work. Splitting
by day (366 queries of about 25 s each, based on the earlier spike) would mean about 2.5 h
of heavy queries per full sync.

The same query on **[QLever](https://qlever.dev)** (University of Freiburg), which serves
Wikidata with live updates ("Complete Wikidata, updated LIVE"), returned every row: 78,876
actors in 13 s, 3.3 s of which was query time. It also declares its total row count, which
makes truncation detectable.

## Decision

**`IndexSync` queries Wikidata through QLever, with one query per sync. The endpoint is
configuration (`index.endpoint`), not code.**

**The query** (`index.WikidataActorQuery`): explicit `PREFIX`es, which QLever requires.
An explicit `xsd:integer(...)` cast on `wikibase:sitelinks`, because on QLever a plain
`>= 5` matches nothing. `STRSTARTS(?imdbId, "nm")` to exclude non-person IMDb ids. And
`GROUP BY ?p` with `MIN` / `MAX` / `SAMPLE`, so each person comes back once, deterministically,
instead of once per occupation, IMDb id or birth-date statement.

**Never trust HTTP 200** (`index.ActorIndexParser`). The whole response is rejected, and
nothing is published, if:
- the body isn't complete, valid JSON: truncated, or an error page;
- the endpoint declares a total row count that doesn't match the rows received;
- the query returns zero actors.

Individual rows without a person IMDb id, an English name, a valid full birth date or a
sitelink count are skipped. When two Wikidata items share an IMDb id, the one with more
sitelinks is kept.

**Publishing:** every actor goes to `ActorTopic`, keyed by IMDb id, as a
`com.imdb.common.model.Actor` with `wikidataId`, `deathDate`, `sitelinks` and `tmdbId`.
`ActorTopic` is **compacted** (set by `kafka-init`, ADR-0034). `IndexSync --dry-run`
fetches and parses without Kafka.

**The wire contract is relaxed** ([ADR-0031](0031-shared-module-owns-wire-codec.md)):
`id`, `name` and `birthDate` are required; every other `Actor` field is optional. The imdb8
producer and `IndexSync` each carry fields the other doesn't. The golden tests pin both
shapes.

**Consumer:** `ActorConsumer` writes only the fields a record carries, so one source never
blanks out the other's columns. It also maintains `actors_by_birthday`
(`((monthDay), sitelinks DESC, idActor)`, as ADR-0032 specified). Because `sitelinks` and
the birth date are part of that key, a change to either would leave the old row behind.
So the consumer reads the previous values first, deletes the stale row, and updates
`actors` **last**, so a replay after a crash still finds the stale row
(`cassandra.BirthdayKey`). `SchemaInitializer` adds the new `actors` columns to an existing
table.

## Consequences

### Positive

- **The full index in one request of about 6–13 s**, instead of an impossible single query
  or about 2.5 h of per-day queries.
- **A truncated result can't be published.** The declared-total check turns the failure
  seen on Wikidata's own service into an error.
- **Verifiable without infrastructure:** `IndexSync --dry-run` runs the real fetch and parse
  (78,866 actors on 2026-09-30).
- **Kafka holds the index** (compacted `ActorTopic`), so replaying the topic rebuilds
  Cassandra.

### Negative

- **A third-party service with no uptime guarantee.** QLever is a public research service.
  If it's down or changes, the sync fails loudly and the existing index stays as it was.
  Nothing falls back to Wikidata's own service.
- **QLever-specific query details** (the integer cast, explicit prefixes). Moving to
  another SPARQL endpoint means re-checking the query.
- **The index is "notable people with any acting occupation", not "actors".** Ranked by
  sitelinks, the top entries are Shakespeare, Trump, Reagan, Chaplin and Dalí. A
  birthday view ordered by sitelinks will put politicians first. Filtering by TMDB's
  department, or on how prominent the actor occupation is, is left for later.
- **Historical birth dates are converted to the modern calendar**, as Wikidata stores them
  (Shakespeare shows 1564-05-03, not 23 April).
- **Nothing is ever removed from the index.** An actor who falls below the threshold keeps
  their last record (no tombstones are published).
- **Not verified end to end.** The consumer's Cassandra writes and the schema change are
  unit-tested only at the key-logic level (`BirthdayKeyTest`). No run against Kafka and
  Cassandra has happened yet (see ADR-0034).
- **Not scheduled.** The daily sync is a manual `IndexSync` run (or
  `docker compose run --rm index-sync`), not a cron job yet.
- **The imdb8 path is still in place.** `NewsProducer` still picks each day's actors from
  the CSV cache and the imdb8 "born today" call. Switching it to `actors_by_birthday`
  belongs with [ADR-0033](0033-news-first-rss-ingestion.md), which replaces that producer.

### Neutral

- `sitelinks` is text in `actors` (ADR-0008's default) and int in `actors_by_birthday`,
  the exception ADR-0032 named.
- The consumer does one read per actor record, the first read-before-write in this
  system. It's cheap: one row by partition key.

## Alternatives considered

### Wikidata's own service, one query per day of the year

It stays on Wikimedia infrastructure. Rejected: 366 queries of about 25 s is roughly 2.5 h
per full sync, heavy load on a shared service, and more code to spread the work out.

### QLever, with a per-day fallback to Wikidata's own service

The most resilient option. Rejected for now as the most code for a sync that can simply be
re-run the next day. It can be added later behind `index.endpoint` if QLever proves
unreliable.

### Wikidata JSON dump

No query limits at all, but a download of tens of gigabytes for about 80,000 rows. Only
worth it far beyond the current index size.

## Verification

- `mvn clean install` runs `ActorIndexParserTest`: rows, skips, duplicate IMDb ids, a
  truncated body with a stack trace, a row-count mismatch, an error page, and the query
  text.
- `WireFormatTest` covers the relaxed contract and the index fields' names.
- `BirthdayKeyTest` covers stale-row detection and "a non-index record never removes an
  entry".
- `cd kafka-producer && mvn exec:java -Dexec.mainClass=IndexSync -Dexec.args=--dry-run`
  prints the actor count and the top five by sitelinks.
- **Not yet done:** run `IndexSync` against Kafka and check that
  `SELECT * FROM imdb_keyspace2.actors_by_birthday WHERE monthDay = 'MM-DD'` returns
  today's actors, most notable first.
