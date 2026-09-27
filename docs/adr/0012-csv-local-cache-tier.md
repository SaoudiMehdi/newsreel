# ADR-0012: Keep a CSV cache/seed tier in the repository

- **Status:** Accepted
- **Date:** 2026-09-27 (retrospective — decision made during initial development)
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0011](0011-api-key-pool-rotation.md), [ADR-0002](0002-kappa-architecture.md), [ADR-0008](0008-cassandra-query-first-data-model.md)

## Context

Two different problems converge on the same answer.

**Problem 1: the daily actor lookup is expensive and almost entirely redundant.**
`NewsProducer` needs the actors born on today's date. Asking the API means
`/actors/list-born-today` plus one `/actors/get-bio` per actor — up to 7 metered requests
([ADR-0011](0011-api-key-pool-rotation.md)) for an answer that is *identical every year*.
Tom Hanks' birthday does not move. Biography data changes on the timescale of years, and
the fields actually used (name, birth date, birth place, gender) essentially never change.

**Problem 2: the reference tables need seeding, and the streaming path cannot do it.**
`movies`, `topRatedMovies` and `actorMovies` hold slow-moving reference data — top-250
rankings, filmographies, movie metadata. Pushing that through Kafka would mean
several hundred one-off API calls published as events, consumed by a Spark job, for data
that changes monthly. That is the batch path Kappa deliberately does not have
([ADR-0002](0002-kappa-architecture.md)).

There is also a demo requirement: the repository should be **clonable and runnable without
an API key**. A reviewer should be able to start Cassandra, run `SchemaInitializer`, and see
populated tables.

## Decision

Maintain a **CSV tier under `src/main/resources`, committed to the repository**, serving
three distinct roles.

**1. Read-through cache for actor discovery.** `NewsProducer.loadActorsFromCsv()` reads
`actor/mostPopularCelebs.csv`, matching month and day. `fillFromApiIfNeeded()` calls the API
only if fewer than `actors.max` (6) are found, and every newly fetched actor is appended via
`addActorToFile()` — so the cache grows and the API is asked less over time.

**2. Snapshot target for bulk reference pulls.** `api.DataSeedRunner` runs one-off,
manually enabled API calls that write CSV snapshots:

| Client | Output |
|---|---|
| `PopularCelebsClient` | `actor/mostPopularCelebs.csv` |
| `TopRatedMoviesClient` | `movie/topRatedMovies.csv` |
| `FilmographyClient` | `movie_actor/allFilmography.csv` |
| `ActorKnownForClient` | `movie_actor/actorKnownFor.csv` |
| `MovieMetadataClient` | `movie/knownMovies.csv` |

**3. Bulk-load source for Cassandra.** `cassandra.CsvDataLoader`, invoked by
`SchemaInitializer`, loads four CSVs directly into the reference tables — bypassing Kafka
entirely. Reference data never enters the stream.

Both modules keep their own copies of the CSVs, referenced by configurable paths
(`csv.actors`, `csv.movies`, `csv.topRated`, `csv.actorMovies`, `csv.mostPopularCelebs`).

## Consequences

### Positive

- **The highest-leverage quota reduction in the system.** Biography lookups drop from ~7
  requests/day to 0 once the cache covers a date. Only `get-all-news` — which must be
  called daily by definition — remains.
- **The repository runs without an API key.** `SchemaInitializer` alone produces a populated
  database. For a portfolio project this is the difference between a reviewer seeing the
  system work and reading about it.
- **Reference data bypasses Kafka**, keeping the streaming path to genuinely streaming
  concerns and keeping [ADR-0002](0002-kappa-architecture.md) honest — no scheduled job
  masquerading as a stream.
- **Self-healing cache.** Every API-sourced actor is written back, so cost decreases
  monotonically with use.
- Human-readable and diffable — a cache you can inspect in a text editor.

### Negative

- **Data in version control.** Every cached actor is a commit. `git log` interleaves code
  history with data churn, and the repository grows monotonically. The untracked strays in
  `git status` (`topRatedMovies.csv` at module root, `actorKnownFor_1.csv`,
  `allFilmography.csv`, `mostPopularCelebs1.csv`) are this consequence in action — output
  paths drifted from the `actor/ movie/ movie_actor/` convention and nobody noticed.
- **The cache never invalidates.** No TTL, no version, no refresh. A biography wrong at
  seed time is wrong forever. Fixing one means editing a CSV by hand.
- **Duplicated across modules.** `mostPopularCelebs.csv`, `knownMovies.csv`,
  `topRatedMovies.csv` and `actorKnownFor.csv` exist in *both* modules' resources with no
  mechanism keeping them in step. They have already diverged — the producer also has
  `mostPopularCelebs2.csv`. A shared module would fix this
  ([ADR-0024](0024-parent-pom-and-shared-module.md)).
- **Node-local, so the producer cannot scale out.** Two instances would maintain divergent
  caches and duplicate API calls. This is the blocker on
  [architecture §9.2](../architecture.md#92-scaling-path-in-dependency-order) step 5.
- **Write path is not atomic or safe.** `addActorToFile()` opens in append mode with no
  lock; a crash mid-write leaves a torn row, and `readAll()` then fails on the whole file.
- **Paths are relative to the working directory**, not classpath resources — despite living
  under `src/main/resources`. So the applications only run from the module directory, and
  the CSVs are *not* the packaged copies inside the JAR. Confusing, and it makes the
  packaged artifact unusable for this purpose.
- **Schema is positional.** `loadActorsFromCsv()` reads `row[0]` and `row[2]`;
  `CsvDataLoader.insertMovies()` reads `r[0], r[1], r[3], r[5], r[6]` — skipping columns 2
  and 4 with no explanation. Reordering a column silently corrupts the load.

### Neutral

- `DataSeedRunner.main()` requires uncommenting steps before use. Crude, but it prevents
  accidentally spending a month's quota — arguably a feature.
- CSV was chosen for inspectability over SQLite or JSON; the positional fragility is the
  price.

## Alternatives considered

### Cache in Cassandra instead of CSV

Architecturally cleaner — one store, no duplication, no version-control churn, and the
producer could scale out against shared state. Rejected because it makes the producer depend
on Cassandra, coupling ingestion to the serving layer that
[ADR-0003](0003-kafka-as-ingestion-buffer.md) deliberately decouples it from, and a cold
start would then require Cassandra *and* an API key. It also loses the key-free demo. **The
right answer once the producer needs to scale**, and the right time to revisit.

### No cache — call the API every day

Rejected: ~7 redundant metered requests daily for data that does not change.

### Cache in a local embedded store (SQLite, RocksDB, H2)

Fixes atomicity, typing and column-order fragility. Rejected on inspectability — a
committed CSV can be read, diffed and hand-corrected in a review; a binary store cannot,
and would be a poor fit for version control.

### Publish reference data through Kafka as events

Uniform path, one ingestion mechanism. Rejected: hundreds of one-off records for
monthly-changing data, and it forces the streaming consumers to handle a bulk-load shape
they otherwise never see.

## Verification

- `NewsProducer.loadActorsFromCsv()`, `fillFromApiIfNeeded()`, `addActorToFile()`.
- `api/DataSeedRunner.java` — commented-out steps.
- `cassandra/CsvDataLoader.java` — four loaders, positional column indices.
- CSVs present under both modules' `src/main/resources/{actor,movie,movie_actor}/`.
- `git status` — untracked strays outside the convention.

## Notes

Immediate cleanups that do not need their own ADR: normalise `DataSeedRunner` output paths
to the `actor/ movie/ movie_actor/` layout, delete or commit the strays, and write via
temp-file-plus-rename in `addActorToFile()`.