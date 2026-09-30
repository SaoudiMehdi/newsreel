# ADR-0037: Remove the imdb8 provider and the CSV seed tier

- **Status:** Accepted
- **Date:** 2026-09-30
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0011](0011-api-key-pool-rotation.md), [ADR-0012](0012-csv-local-cache-tier.md), [ADR-0027](0027-tmdb-as-sole-data-provider.md), [ADR-0032](0032-wikidata-actor-index.md), [ADR-0033](0033-news-first-rss-ingestion.md), [ADR-0036](0036-feedpoller-and-newsmatcher.md)

## Context

[ADR-0032](0032-wikidata-actor-index.md) and [ADR-0033](0033-news-first-rss-ingestion.md)
planned to retire the unofficial imdb8 API (RapidAPI), its key rotation
([ADR-0011](0011-api-key-pool-rotation.md)) and the CSV cache and seed tier
([ADR-0012](0012-csv-local-cache-tier.md)) once nothing live read them. After
[ADR-0036](0036-feedpoller-and-newsmatcher.md) that point was reached. The actor index
comes from Wikidata (`IndexSync`) and news from RSS feeds (`FeedPoller`). What remained was:

- The imdb8 clients (`api/`, `work/`, `ImdbApiClient`, `ApiKeyRotator`) and `DataSeedRunner`,
  which could only be run by hand with `IMDB_API_KEYS`.
- The CSV helpers (`util/`) and 10 CSV files across both modules.
- `CsvDataLoader`, which `SchemaInitializer` ran to load four of those CSVs into `movies`,
  `topRatedMovies`, `actors` and `actorMovies`.
- The `News` model, and `birthPlace` / `gender` on `Actor`, which only imdb8 records set.
- Two dependencies used by nothing else: Unirest 1.4.9 (an abandoned coordinate, which also
  pulled in Apache HttpComponents) and OpenCSV.

Their only remaining job was filling `movies`, `topRatedMovies` and `actorMovies`, which
nothing in the pipeline reads. ADR-0032 had already named losing that movie data as
"left to a separate decision".

## Decision

**Remove the imdb8 provider, the CSV seed tier and everything that only served them.
Stop creating and loading the three movie tables; leave existing data in place.**

**Removed:**
- **Code:** `api/**`, `work/**`, `util/{CsvPaths,CsvFiles,Movie,SimpleDate}`,
  `CsvFilesTest`, `CsvDataLoader`; `News` and `NewsFields`; `Actor.birthPlace`,
  `Actor.gender` and `Actor.toArray()`.
- **Data:** every CSV under both modules' `src/main/resources`.
- **Dependencies:** `unirest-java` and `opencsv`, from the parent POM and both modules.
- **Config:** the `api.*` and `csv.*` keys. `IMDB_API_KEYS` is no longer read anywhere.
- **Images:** the `Dockerfile` no longer copies module resources into `/app`, because no
  relative file paths remain. `config.properties` and `logback.xml` ship inside the jars.

**Schema:**
- `SchemaInitializer` now only creates the keyspace and the tables the pipeline writes:
  `actors`, `actors_by_birthday`, `news`, `news_by_actor`.
- `movies`, `topRatedMovies` and `actorMovies` are no longer created or loaded. Existing
  tables and data aren't dropped.
- New `actors` tables are created without `birthPlace` / `gender`. Existing tables keep
  those columns; they just stop being written.

**Compatibility:** `Actor.fromJson` ignores fields it doesn't know, so old imdb8 records in
`ActorTopic` still parse (`WireFormatTest.oldImdb8RecordStillParses`).

## Consequences

### Positive

- **No API key anywhere, and no unofficial provider.** Every data source in the repository
  is public (Wikidata via QLever, RSS feeds).
- **Two dependencies fewer**, and with them an abandoned HTTP client and its transitive tree.
- **A smaller surface:** 24 Java files and 10 CSV files removed, and no data committed to
  git any more. Every change to a cached actor used to be a commit (ADR-0012's main cost).
- **`SchemaInitializer` is purely schema**, so it doesn't need to run from a particular
  working directory.

### Negative

- **Movie data is gone from new installs:** movie metadata, the top-250 ranking and
  actor filmographies. Nothing in the pipeline read them, but they were the only movie
  data in the project. Bringing them back needs a source: TMDB credits (optional
  enrichment via `tmdbId`, ADR-0032) or IMDb's public `title.*` datasets. That would be a
  separate decision.
- **`birthPlace` and `gender` are no longer collected.** Wikidata has both (`P19`, `P21`)
  if they're wanted back in the index query.
- **Existing Cassandra tables and columns are orphaned rather than dropped.** A clean
  install won't have them; an old one keeps them until dropped by hand.

### Neutral

- [ADR-0011](0011-api-key-pool-rotation.md), [ADR-0012](0012-csv-local-cache-tier.md) and
  [ADR-0027](0027-tmdb-as-sole-data-provider.md) describe code that no longer exists; the
  records stay as history.

## Alternatives considered

### Keep `DataSeedRunner` and the movie tables as an optional extra

This would keep the movie data. Rejected: it needs an API key for an unofficial,
request-metered provider, keeps two dependencies alive for a manual step, and feeds tables
nothing reads.

### Drop the orphaned tables and columns in `SchemaInitializer`

It would give a cleaner schema on old installs. Rejected: dropping data is irreversible,
and there's no need to do it automatically.

## Verification

- No `api/`, `work/` or `util/` package under `kafka-producer/src`, and no `*.csv` under
  either module's `src/main/resources`.
- `mvn dependency:tree` resolves no `unirest`, `opencsv` or `httpcomponents` artifact.
- `mvn clean install` passes (60 tests), including `WireFormatTest.oldImdb8RecordStillParses`.
- `grep -rn IMDB_API_KEY --include=*.java .` finds nothing.
