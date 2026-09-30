# Global Architecture

> Status: reflects the code on `develop` as of 2026-09-30.
> Every numbered decision below links to the ADR that records it. See [`docs/adr/`](adr/README.md).

> **Sections 1–12 describe the system as it runs today**: plain Kafka consumers (Spark was
> removed by [ADR-0026](adr/0026-replace-spark-with-plain-kafka-consumers.md)), Java 21, a
> parent POM with a shared `imdb-common` module, and still the imdb8 provider with its
> CSV cache. **§13 and §14 are proposals.** §14 is the v2 redesign, and
> [§14.6](#146-revision-after-the-data-source-spike-proposed-2026-09-28) revises it
> to be news-first (Wikidata actor index + RSS ingestion) after a data-source spike. §13's
> Structured Streaming / Avro path is superseded in part by §14; see the note at the top
> of §14 for exactly what survives.

## Table of Contents

- [1. Why this architecture exists](#1-why-this-architecture-exists)
- [2. System context (C4 level 1)](#2-system-context-c4-level-1)
- [3. Containers (C4 level 2)](#3-containers-c4-level-2)
- [4. Components (C4 level 3)](#4-components-c4-level-3)
- [5. Runtime views](#5-runtime-views)
- [6. Data architecture](#6-data-architecture)
- [7. Delivery semantics and correctness](#7-delivery-semantics-and-correctness)
- [8. Failure modes](#8-failure-modes)
- [9. Scaling model](#9-scaling-model)
- [10. Cross-cutting concerns](#10-cross-cutting-concerns)
- [11. Quality attributes](#11-quality-attributes)
- [12. Known limitations](#12-known-limitations)
- [13. Target architecture](#13-target-architecture)
- [14. The v2 redesign (proposed, full rewrite)](#14-the-v2-redesign-proposed-full-rewrite)

---

## 1. Why this architecture exists

### 1.1 The problem

IMDb-style entertainment data has two very different shapes, and a single storage
strategy serves neither well:

| Data shape | Example | Change frequency | Access pattern |
|---|---|---|---|
| **Reference data** | Actor biographies, movie metadata, top-250 ranking | Weeks to months | Read-heavy, point lookups by ID |
| **Event data** | News articles about an actor, published continuously | Minutes | Append-only, read by actor and by time |

The upstream provider (IMDb Alternative API on RapidAPI) makes this harder in three
specific ways:

1. **It is request-metered.** Each API key has a hard monthly quota. Every read is a
   cost, so the same datum must never be fetched twice for two different consumers.
2. **It is pull-only.** There are no webhooks and no change feed. "Real-time" has to be
   manufactured by a poller.
3. **It is unreliable under quota pressure.** Exceeding a quota returns a `200 OK` with a
   `message` field instead of data — a silent failure that looks like success.

### 1.2 The forces

| Force | Consequence for the design |
|---|---|
| The API is the scarcest resource in the system | Fetch once, fan out to many consumers → needs a durable buffer, not direct calls |
| News articles arrive as a stream, reference data as a snapshot | Two ingestion paths, one storage layer |
| Downstream readers want sub-100 ms point lookups | Serving store must be indexed by access pattern, not normalised |
| Enrichment (tag extraction) is CPU-bound and per-record | Must be horizontally partitionable, and must not block ingestion |
| A failure in enrichment must not lose the fetched data | Ingestion and processing must be decoupled by a replayable log |

### 1.3 Why *these* components

**Why a log (Kafka) and not direct HTTP → database?**
The API quota makes re-fetching expensive, and enrichment is the part most likely to
break (bad parse, Cassandra down, a bug in the tag extractor). A durable log means a
crash in the processing layer costs a replay, not a re-fetch. It also decouples
deployment: the producer and the consumers are restarted independently.
→ [ADR-0003](adr/0003-kafka-as-ingestion-buffer.md)

**Why plain Kafka consumers and not a stream processor?**
The processing is per-record and stateless: parse, derive tags, upsert. There are no
windows, joins or aggregations. Spark was originally picked for enrichment work that
might need them ([ADR-0006](adr/0006-spark-streaming-dstream-api.md)), but it ran in
`local[*]` and collected every batch to the driver, so it did no distributed work while
adding a restart-data-loss bug and an end-of-life dependency stack. A `KafkaConsumer` loop
per topic in a consumer group already gives what's needed: parallelism across
partitions, offsets committed after the write, and scale-out by adding instances. If
stateful processing is ever needed, Kafka Streams is the next step, not a cluster
framework.
→ [ADR-0026](adr/0026-replace-spark-with-plain-kafka-consumers.md) (supersedes 0006, 0007, 0010 and 0018)

**Why Cassandra and not PostgreSQL?**
The serving workload is overwhelmingly "give me everything about this ID" — a partition
read. Writes are idempotent upserts keyed by an IMDb ID, which is exactly Cassandra's
happy path: no read-before-write, no unique-constraint contention, and a replay of the
same Kafka record produces a byte-identical row. This is what lets the pipeline get away
with at-least-once delivery instead of building transactional exactly-once.
→ [ADR-0008](adr/0008-cassandra-query-first-data-model.md), [ADR-0009](adr/0009-at-least-once-with-idempotent-upserts.md)

**Why no batch layer?**
A batch layer exists to recompute views from an immutable master dataset. Here, the
master dataset is the upstream API, which we cannot afford to re-read in full, and
Kafka's retention window is the practical replay horizon. A batch layer would add a
second code path computing the same views with no source to recompute from.
→ [ADR-0002](adr/0002-kappa-architecture.md)

### 1.4 Explicit non-goals

- **Not a full IMDb mirror.** Coverage is deliberately narrow: actors born today, plus
  a seeded slice of popular celebrities and top-rated movies.
- **Not multi-tenant, not authenticated.** There is no serving API yet
  ([ADR-0022](adr/0022-read-api-over-cassandra.md) proposes one).
- **Not exactly-once.** See [§7](#7-delivery-semantics-and-correctness); this is a
  deliberate trade, not an oversight.

---

## 2. System context (C4 level 1)

```mermaid
graph LR
    subgraph external["External"]
        API["IMDb Alternative API<br/>(RapidAPI · imdb8)<br/>request-metered, pull-only"]
    end

    subgraph system["IMDb Streaming Pipeline"]
        P["Ingestion<br/>(kafka-producer)"]
        K["Event log<br/>(Apache Kafka)"]
        S["Enrichment<br/>(stream-processor)"]
        C[("Serving store<br/>(Apache Cassandra)")]
    end

    CONS["Downstream consumers<br/>(future REST API, BI, notebooks)"]

    API -->|"HTTPS · JSON"| P
    P -->|"produce · JSON"| K
    K -->|"consume · JSON"| S
    S -->|"CQL upsert"| C
    C -->|"CQL point read"| CONS

    style external fill:#f5f5f5,stroke:#999
    style system fill:#eef6ff,stroke:#4a7fb5
```

| Actor / system | Relationship | Notes |
|---|---|---|
| IMDb Alternative API | Upstream, pulled | Metered per key; key pool with rotation ([ADR-0011](adr/0011-api-key-pool-rotation.md)) |
| Downstream consumers | Read Cassandra directly today | No API layer yet |
| Operator | Runs each process manually, or the whole stack with `docker compose up` | Compose is local dev tooling, not orchestration ([ADR-0021](adr/0021-docker-compose-local-environment.md), [ADR-0034](adr/0034-docker-compose-kraft-java21.md)) |

---

## 3. Containers (C4 level 2)

```mermaid
graph TB
    API["IMDb API"]

    subgraph ingest["kafka-producer · JVM process"]
        PA["ProducerApplication<br/>(main + shutdown hook)"]
        NP["NewsProducer<br/>(wall-clock scheduler)"]
        AP["ActorProducer<br/>(shared KafkaProducer)"]
        SEED["DataSeedRunner<br/>(manual, one-off)"]
    end

    subgraph kafka["Apache Kafka"]
        TA["ActorTopic<br/>key = idActor"]
        TN["NewsTopic<br/>key = news id"]
    end

    subgraph proc["stream-processor"]
        ASC["ActorConsumer<br/>JVM process · KafkaConsumer"]
        NSC["NewsConsumer<br/>JVM process · KafkaConsumer"]
        INIT["SchemaInitializer<br/>(manual, one-off)"]
    end

    CSV[("CSV files<br/>src/main/resources")]
    CASS[("Cassandra<br/>imdb_keyspace2")]

    API -->|"HTTPS"| NP
    API -->|"HTTPS"| SEED
    SEED -->|"write"| CSV
    CSV -->|"read cache"| NP
    NP -->|"append new actor"| CSV
    PA --> NP
    NP --> AP
    AP -->|"produce"| TA
    NP -->|"produce"| TN
    TA -->|"poll · commit after write"| ASC
    TN -->|"poll · commit after write"| NSC
    ASC -->|"CQL"| CASS
    NSC -->|"CQL"| CASS
    CSV -.->|"bulk seed"| INIT
    INIT -->|"DDL + CQL"| CASS

    style ingest fill:#fff4e6,stroke:#d68910
    style kafka fill:#eaf4ea,stroke:#4a8f4a
    style proc fill:#eef6ff,stroke:#4a7fb5
```

### Container responsibilities

| Container | Deployable | Responsibility | Decisions |
|---|---|---|---|
| `kafka-producer` | `ProducerApplication` | Poll the API, cache actors locally, publish actor and news events on a wall-clock schedule | [ADR-0012](adr/0012-csv-local-cache-tier.md), [ADR-0014](adr/0014-wall-clock-news-replay-scheduler.md) |
| `kafka-producer` (batch) | `api.DataSeedRunner` | One-off bulk pulls into CSV. Not part of the streaming path | [ADR-0012](adr/0012-csv-local-cache-tier.md) |
| `kafka-producer` (index) | `IndexSync` | Daily: one SPARQL query to QLever (live Wikidata) → about 79k actors → compacted `ActorTopic` | [ADR-0032](adr/0032-wikidata-actor-index.md), [ADR-0035](adr/0035-qlever-for-the-actor-index.md) |
| Kafka | external | Durable, replayable decoupling buffer | [ADR-0003](adr/0003-kafka-as-ingestion-buffer.md), [ADR-0004](adr/0004-topic-per-entity-keyed-by-id.md) |
| `stream-processor` | `ActorConsumer` | `ActorTopic` → `actors` table; consumer group `imdb-actor-consumer` | [ADR-0026](adr/0026-replace-spark-with-plain-kafka-consumers.md), [ADR-0017](adr/0017-one-spark-application-per-topic.md) (one process per topic, carried forward) |
| `stream-processor` | `NewsConsumer` | `NewsTopic` → tag extraction → `newsTable`; consumer group `imdb-news-consumer` | [ADR-0026](adr/0026-replace-spark-with-plain-kafka-consumers.md), [ADR-0015](adr/0015-frequency-based-tag-extraction.md) |
| `stream-processor` (setup) | `cassandra.SchemaInitializer` | Keyspace + tables + CSV bulk load | [ADR-0008](adr/0008-cassandra-query-first-data-model.md) |
| Cassandra | external | Serving store | [ADR-0008](adr/0008-cassandra-query-first-data-model.md) |

The build is a Maven multi-module project: a root parent POM that manages every
dependency version, and a shared `imdb-common` module that owns the Kafka wire contract
(the `Actor`/`News` models, their JSON codec, the field-name constants, the topic names)
and the one `AppConfig`. The producer serialises with `toJson()` and the consumers parse
with `fromJson()`, so both sides use the same code. This replaces the standalone modules
of [ADR-0016](adr/0016-standalone-maven-modules.md). It was proposed in
[ADR-0024](adr/0024-parent-pom-and-shared-module.md) and built as amended by
[ADR-0031](adr/0031-shared-module-owns-wire-codec.md).

---

## 4. Components (C4 level 3)

### 4.1 kafka-producer

```
ProducerApplication ──▶ NewsProducer (Runnable, own thread + shutdown hook)
                            │
                            ├─▶ loadActorsFromCsv()      mostPopularCelebs.csv, match month/day
                            ├─▶ fillFromApiIfNeeded()     top up to actors.max (6)
                            │       ├─▶ ActorBornTodayClient
                            │       ├─▶ ActorBiographyClient
                            │       ├─▶ ActorProducer ──▶ ActorTopic
                            │       └─▶ addActorToFile()  append to CSV
                            ├─▶ buildNewsMap()            ActorNewsClient, index by "HH:mm"
                            └─▶ emit loop                 1 s tick; publish when clock matches
```

| Component | File | Role |
|---|---|---|
| `ImdbApiClient` | `api/ImdbApiClient.java` | Single HTTP choke point: retry loop, rate-limit detection, key rotation |
| `ApiKeyRotator` | `work/ApiKeyRotator.java` | Standalone key-health probe against a fixed test URL |
| `api/actor/*`, `api/movie/*` | 12 clients | One class per API endpoint, each returning domain objects or writing CSV |
| `util/{Movie,SimpleDate}` | | Producer-only models (not on the wire) |
| `IndexSync`, `index/*` | `IndexSync.java`, `index/` | `WikidataActorQuery` (QLever SPARQL), `SparqlClient` (JDK HTTP), `ActorIndexParser` (rejects truncated or inconsistent responses as a whole); `--dry-run` without Kafka |
| `AppConfig`, `Actor`, `News`, `Topics` | `imdb-common` | Shared config loader and wire contract, see §4.3 |

The one-class-per-endpoint layout is what makes [ADR-0011](adr/0011-api-key-pool-rotation.md)
workable: every client routes through `ImdbApiClient.getResponseApi()`, so quota handling
lives in exactly one place.

### 4.2 stream-processor

```
ActorConsumer / NewsConsumer   (main + JVM shutdown hook → shutdown() → consumer.wakeup())
    │
    ├─ KafkaConsumer(group.id, enable.auto.commit=false, auto.offset.reset=earliest)
    ├─ CassandraConnector.connectdb() ─▶ Session.prepare(INSERT …)
    └─ CommitAfterWriteLoop: poll(500 ms)                ← consumer/CommitAfterWriteLoop.java
         └─ per record: Actor/News.fromJson()          ← imdb-common codec (ADR-0031)
                        [News only: processBody() → top-10 tags, ADR-0015]
                        session.execute(bound INSERT)   ← idempotent upsert (ADR-0009)
                        commitSync(offset + 1)          ← only after the write (ADR-0026)
                        on DriverException: seek back + pause + backoff, retry (§7.2)
```

| Component | File | Role |
|---|---|---|
| `ActorConsumer`, `NewsConsumer` | `ActorConsumer.java`, `NewsConsumer.java` | One process per topic, each its own consumer group; per-record decode → upsert → commit |
| `CassandraConnector` | `cassandra/CassandraConnector.java` | `AutoCloseable` wrapper over `Cluster`/`Session`; owns the `cassandra.keyspace` setting (validated, used by every statement) |
| `SchemaInitializer` | `cassandra/SchemaInitializer.java` | Sequences `KeyspaceCreator` → `TableCreator` → `CsvDataLoader` |
| `KeyspaceCreator` | | `SimpleStrategy`, RF=1 — single-node dev topology |
| `TableCreator` | | Five `CREATE TABLE IF NOT EXISTS`, all columns `text` |
| `CsvDataLoader` | | Row-by-row prepared-statement inserts from four CSVs |
| `AppConfig`, `Actor`, `News`, `Topics` | `imdb-common` | Shared config loader and wire contract, see §4.3 |

### 4.3 imdb-common

| Component | File | Role |
|---|---|---|
| `AppConfig` | `config/AppConfig.java` | Classpath `config.properties` loader, fails fast in a static initialiser. Each deployable ships its own `config.properties`; this module ships none |
| `Actor`, `News` | `model/*.java` | Wire models. `toJson()` is what the producer writes; `fromJson()` is what the consumers read ([ADR-0005](adr/0005-json-wire-format.md)) |
| `ActorFields`, `NewsFields` | `contract/*.java` | JSON field-name constants, used only by the codec |
| `Topics` | `contract/Topics.java` | Topic names: config key plus one shared default |
| `WireFormatTest` | `src/test/…` | Round trip through the real codec, plus golden tests pinning the literal field names ([ADR-0031](adr/0031-shared-module-owns-wire-codec.md)) |

Its only dependency is `org.json`. Keep it small: a change here forces both deployables
to rebuild.

---

## 5. Runtime views

### 5.1 Daily actor discovery (once per calendar day)

```mermaid
sequenceDiagram
    participant NP as NewsProducer
    participant CSV as mostPopularCelebs.csv
    participant API as IMDb API
    participant AP as ActorProducer
    participant K as Kafka

    Note over NP: SimpleDate changed → reset state
    NP->>CSV: readAll(), filter month/day == today
    CSV-->>NP: cached actor IDs
    alt fewer than actors.max (6)
        NP->>API: GET /actors/list-born-today
        API-->>NP: candidate nconst list
        loop each candidate, until 6 reached
            NP->>API: GET /actors/get-bio
            API-->>NP: Actor
            NP->>AP: run()
            AP->>K: produce ActorTopic, key=idActor
            NP->>CSV: append row
        end
    end
    loop each actor
        NP->>API: GET /actors/get-all-news
        API-->>NP: articles for today
        Note over NP: index into newsMap["HH:mm"]
    end
```

The CSV acts as a quota shield: once an actor's birthday row is cached, that actor is
never re-fetched on subsequent years. Only the news call repeats daily.

### 5.2 News emission (continuous, 1 s tick)

```mermaid
sequenceDiagram
    participant NP as NewsProducer
    participant K as Kafka
    participant NSC as NewsConsumer
    participant CASS as Cassandra

    loop every second
        Note over NP: timeKey = now("HH:mm")
        alt newsMap has timeKey
            NP->>K: produce each News to NewsTopic (key = news id)
            Note over NP: newsMap.remove(timeKey) — emit once
        else
            Note over NP: sleep(1000)
        end
    end

    loop poll(500 ms)
        NSC->>K: poll NewsTopic (group imdb-news-consumer)
        K-->>NSC: records
        loop each record
            Note over NSC: News.fromJson() → processBody(): tokenise → drop stopwords → top 10 by frequency
            NSC->>CASS: BoundStatement upsert into newsTable
            NSC->>K: commitSync(offset + 1)
        end
    end
```

Wall-clock scheduling replays each article at its real publication minute, turning a
bounded daily API response into a stream spread across the day
([ADR-0014](adr/0014-wall-clock-news-replay-scheduler.md)).

### 5.3 One-off setup

```
SchemaInitializer
  └─ KeyspaceCreator   CREATE KEYSPACE <cassandra.keyspace, default imdb_keyspace2> (SimpleStrategy, RF=1)
  └─ TableCreator      movies, topRatedMovies, actors, actorMovies, newsTable
  └─ CsvDataLoader     knownMovies.csv, topRatedMovies.csv,
                       mostPopularCelebs.csv, actorKnownFor.csv
```

Each step opens and closes its own `CassandraConnector`.

---

## 6. Data architecture

### 6.1 Tiers

| Tier | Store | Durability | Purpose |
|---|---|---|---|
| Source of record | IMDb API | External | Authoritative, metered |
| Local cache / seed | CSV under `src/main/resources` | Committed to git | Quota shield + bulk-load source |
| Event log | Kafka topics | Retention-bounded | Replay horizon, decoupling |
| Serving | Cassandra `imdb_keyspace2` | RF=1 (dev) | Point reads by ID |

CSV-in-the-repo is a deliberate trade for a self-contained demo, with the consequence
that data changes show up as source-control churn
([ADR-0012](adr/0012-csv-local-cache-tier.md)).

### 6.2 Logical model

```mermaid
erDiagram
    ACTOR ||--o{ NEWS : "subject of"
    ACTOR }o--o{ MOVIE : "known for"
    MOVIE ||--o| TOP_RATED : "ranked in"

    ACTOR {
        text idActor PK
        text name
        text birthDate
        text birthPlace
        text gender
    }
    NEWS {
        text id PK
        text head
        text body
        text link
        text id_actor
        text publishTime
        text common_words "derived: top 10 tags"
    }
    MOVIE {
        text idMovie PK
        text title
        text rating
        text releaseDate
        text runningTimeInMinutes
    }
    TOP_RATED {
        text idMovie PK
        text ranking
    }
```

### 6.3 Physical tables and the queries they serve

| Table | Partition key | Clustering | Query it answers |
|---|---|---|---|
| `actors` | `idActor` | — | Actor profile by ID; each source writes only its own fields (imdb8: birthPlace/gender; index: wikidataId/deathDate/sitelinks/tmdbId) |
| `actors_by_birthday` | `monthDay` | `sitelinks DESC`, `idActor` | Actors born on a given day, most notable first; the consumer deletes a stale row when sitelinks or the birth date change ([ADR-0035](adr/0035-qlever-for-the-actor-index.md)) |
| `movies` | `idMovie` | — | Movie metadata by ID |
| `topRatedMovies` | `idMovie` | — | Is this movie in the top 250, and where |
| `actorMovies` | `idActor` | `idMovie` | Filmography for an actor |
| `newsTable` | `id` | — | Article by ID |

Every column is `text`, including ratings, dates and rankings — a deliberate
"store what the API gave us" choice that keeps ingestion immune to upstream format
drift and pushes parsing to read time
([ADR-0008](adr/0008-cassandra-query-first-data-model.md)).

**The gap this model has:** `newsTable` is partitioned by article ID only, so *"latest
news for actor X"* — the system's most obvious read — requires a full scan. A
query-first model needs a second table partitioned by `id_actor` and clustered by
`publishTime DESC`. This is the clearest piece of unfinished modelling work; see
[§12](#12-known-limitations).

---

## 7. Delivery semantics and correctness

### 7.1 What each hop guarantees

| Hop | Mechanism | Guarantee |
|---|---|---|
| API → producer | `api.retry.max=3`, 2 s sleep, key rotation | Best-effort; returns `null` when exhausted |
| Producer → Kafka | `acks=all`, `retries=3`, `enable.idempotence=true`, async callback | At-least-once without retry duplicates; a send that fails after its retries is logged and lost |
| Kafka → consumer | `CommitAfterWriteLoop`: `poll()`, auto-commit off, `commitSync(offset + 1)` after each successful write; a Cassandra failure rewinds and pauses the partition, then retries with backoff | At-least-once, **including across restarts and Cassandra outages**; only records that can't be decoded are skipped (§7.2) |
| Consumer → Cassandra | Prepared `INSERT` on the primary key | Idempotent upsert: replays converge |

**End to end: at-least-once, made safe by idempotent writes.** Because every write is a
full-row upsert keyed by an immutable IMDb ID, processing the same record twice yields
the identical row. This is the load-bearing property of the whole design
([ADR-0009](adr/0009-at-least-once-with-idempotent-upserts.md)) — it is what makes
exactly-once machinery unnecessary.

<!-- Old anchor kept on purpose: ADRs 0006, 0009, 0018 and 0022 link to it and ADR files are never edited. -->
<a id="72-where-the-guarantee-breaks-restart"></a>

### 7.2 Where the guarantee breaks: failed records

**Restarts are safe.** Offsets are committed only after the Cassandra write succeeds, so
a consumer that crashes or is restarted resumes from its last committed offset and
replays anything after it. A new consumer group starts from the earliest retained offset
(`auto.offset.reset=earliest`). Replays are duplicates, not gaps, and the idempotent
upsert absorbs them. This is what
[ADR-0026](adr/0026-replace-spark-with-plain-kafka-consumers.md) fixed; under Spark, a
restart resumed from the *latest* offset and silently skipped everything produced while
the consumer was down.

**Transient failures are retried; nothing commits past them.** Kafka offsets are per
partition, not per record, so committing any later record in a partition implicitly
acknowledges every record before it. Both consumers therefore run through
`consumer.CommitAfterWriteLoop`, which splits failures in two:

| Failure | Classified by | What happens |
|---|---|---|
| **Transient**: Cassandra unreachable, timeouts, missing table | the handler throws a Cassandra `DriverException` | The partition is **rewound** to the failed record (`seek`) and **paused**. It resumes after an exponential backoff (1 s doubling to a 30 s cap, reset on the next success), and the same record is retried. Later records in that partition wait, so nothing commits past the failure. Other partitions keep flowing. |
| **Poison**: malformed JSON, a missing required field | any other exception | Retrying can never succeed, so the record is logged at `ERROR` (partition, offset, exception) and **deliberately committed past**. |

So a Cassandra outage now costs latency, not data: the consumer keeps polling, which
keeps it in its group and lets it respond to shutdown, but it retries the same record
until Cassandra returns. A permanent Cassandra-side error, such as a table that doesn't
exist, also counts as transient. It is retried at the 30 s cap and logged at `WARN` every
time, until someone fixes it (for example by running `SchemaInitializer`). That's
deliberate: waiting is the right response to a fixable schema problem, and skipping would
lose the data.

The one remaining break is by design: **poison records are skipped**, and recorded only
in the log. [ADR-0020](adr/0020-dead-letter-topic.md)'s dead-letter topic would keep them
somewhere that can be inspected and replayed. See [§12](#12-known-limitations).

*History:* before `CommitAfterWriteLoop`, a failed record was simply not committed and
the loop moved on. The next successful record in the partition then committed past it,
so transient failures were lost as well, even though the code comment claimed they would
be "redelivered on restart".

### 7.3 Ordering

Both topics are keyed (`idActor`, news `id`), so all records for one entity land on one
partition and are ordered per key. With the documented single-partition topics, ordering
is total. Under [ADR-0004](adr/0004-topic-per-entity-keyed-by-id.md) the keying is what
preserves per-entity ordering when partitions are added later.

### 7.4 Error handling

Per-record error handling lives in one place, `CommitAfterWriteLoop` (§7.2). Each
consumer supplies only a handler (decode + write) and a rule saying which exceptions are
transient: `e instanceof DriverException`. Transient failures pause and retry the
partition; everything else is logged and skipped, so one malformed record can't wedge
the stream. The loop is unit-tested against Kafka's `MockConsumer`, with no broker needed:
retry, blocked commits, skip, backoff, per-partition isolation and shutdown.
[ADR-0020](adr/0020-dead-letter-topic.md) would add a dead-letter topic for the skipped
records.

---

## 8. Failure modes

| Failure | Current behaviour | Detection | Gap |
|---|---|---|---|
| All API keys over quota | `getResponseApi` returns `null` after 3 attempts; caller may NPE or skip | `log.error` only | No alert, no backoff beyond 2 s |
| Quota response looks like success | `isRateLimited()` inspects `body[0].message` — heuristic, brittle if the API changes shape | — | Should key off HTTP 429 / `x-ratelimit-*` headers |
| Kafka broker down at startup | `KafkaProducer` construction succeeds; `send()` callbacks fail | `log.error` per record | Records lost after `retries=3` |
| Kafka down mid-run | Producer buffers, then blocks on `max.block.ms`, then throws | — | No circuit breaker |
| Cassandra down | `DriverException` → partition rewound and paused, retried with 1–30 s backoff; nothing commits past the failure | `log.warn` per retry | None for data; latency grows until Cassandra returns ([§7.2](#72-where-the-guarantee-breaks-failed-records)) |
| Cassandra table/keyspace missing | Treated as transient: retried at the 30 s cap until the schema exists | `log.warn` every retry | That partition stalls until someone runs `SchemaInitializer`; no data lost |
| Malformed JSON / missing field | `fromJson()` throws → logged and deliberately committed past | `log.error` with partition and offset | Record exists only in the log, not inspectable or replayable ([ADR-0020](adr/0020-dead-letter-topic.md)) |
| Consumer crash / restart | Resumes from the last committed offset; uncommitted records are replayed | — | None: duplicates, absorbed by the idempotent upsert |
| Consumer group rebalance | Partitions move between instances; the new owner starts from the committed offset | — | Duplicates of in-flight records, absorbed by the upsert |
| CSV write fails | Actor published to Kafka but not cached → re-fetched next year | `log.error` | Cost is quota, not correctness |
| Clock skew / process restart mid-day | `newsMap.remove(timeKey)` already consumed the minute; a restart rebuilds the map and re-emits | — | Duplicates, absorbed by idempotent upsert |

---

## 9. Scaling model

### 9.1 Today

Everything is single-node: one Kafka broker, single-partition topics, one instance of each
consumer, `SimpleStrategy` RF=1 Cassandra, and one producer thread. The throughput ceiling
is set by the API quota long before any component saturates.

### 9.2 Scaling path, in dependency order

```mermaid
graph LR
    A["Increase topic<br/>partitions"] --> B["Run more consumer<br/>instances per group"]
    B --> C["Batch commits<br/>(per poll, not per record)"]
    C --> D["Cassandra: NetworkTopologyStrategy<br/>RF≥3, LOCAL_QUORUM"]
    D --> E["Producer: replace per-actor<br/>API calls (§14.6)"]
```

1. **Partitions first.** Keying is already correct ([ADR-0004](adr/0004-topic-per-entity-keyed-by-id.md)),
   so raising the partition count is a config change that preserves per-entity ordering.
2. **Then more consumer instances.** Each consumer is a member of a consumer group, so
   starting N instances of `ActorConsumer` or `NewsConsumer` spreads the partitions across
   them automatically, up to one instance per partition. No code change is needed, because
   neither consumer keeps state between records
   ([ADR-0026](adr/0026-replace-spark-with-plain-kafka-consumers.md)).
3. **Then batch the commits.** Each record costs a synchronous Cassandra write *and* a
   synchronous `commitSync`, a broker round trip. Committing once per poll batch, and
   executing writes asynchronously within a batch, removes most of that per-record
   latency. The change belongs in `CommitAfterWriteLoop`, and a batch commit must stop at
   the first record that hasn't succeeded, to keep §7.2's guarantee.
4. **Then replication.** RF=1 means any node loss is data loss.
5. **Producer scale-out is last.** Today it's quota-bound, not CPU-bound: every actor costs
   API calls, and discovery state lives in a node-local CSV. §14.6 removes both: an index
   synced in bulk from Wikidata, and news ingested per feed rather than per actor.

### 9.3 Constraints worth naming

- **Per-record synchronous commit and write** (see step 3): fine at tens of records a day,
  and the first thing to change under real volume.
- **The CSV cache is node-local**, so producer instances can't share discovery state
  ([ADR-0012](adr/0012-csv-local-cache-tier.md); retired by §14.6).
- **The Cassandra driver is the end-of-life 3.x line**
  ([ADR-0030](adr/0030-datastax-driver-4-migration.md)). It isn't a scaling blocker at
  this size, but it limits which Cassandra features and security fixes are available.

---

## 10. Cross-cutting concerns

| Concern | Current state | Decision |
|---|---|---|
| Configuration | `config.properties` on the classpath per module, fail-fast static loader, defaults in code; any key can be overridden by an environment variable (`kafka.broker` → `KAFKA_BROKER`) | [ADR-0013](adr/0013-env-vars-for-secrets.md), [ADR-0034](adr/0034-docker-compose-kraft-java21.md) |
| Secrets | `IMDB_API_KEYS` / `IMDB_API_KEY` env vars only; never in the properties file or git | [ADR-0013](adr/0013-env-vars-for-secrets.md) |
| Logging | SLF4J 2 with Logback in both modules, configured by each module's `logback.xml` | — |
| Serialization | JSON strings via `org.json` (codec in `imdb-common`), `String` (de)serializers | [ADR-0005](adr/0005-json-wire-format.md) |
| Lifecycle | JVM shutdown hook in each process. Producer: `shutdown()` → `flush()` + `close()` in `finally`. Consumers: `shutdown()` → `consumer.wakeup()` → `close()` in `finally` | — |
| Metrics | None | [ADR-0023](adr/0023-observability-stack.md) |
| Tracing | None | [ADR-0023](adr/0023-observability-stack.md) |
| Tests | JUnit 4: wire format (`imdb-common`), CSV writes (`kafka-producer`), consumer commit/retry loop against `MockConsumer` (`stream-processor`); no integration tests | — |
| Build | Maven multi-module (parent POM + `imdb-common`), Java 21, one `mvn clean install` at the root | [ADR-0024](adr/0024-parent-pom-and-shared-module.md), [ADR-0031](adr/0031-shared-module-owns-wire-codec.md) |
| Packaging | `mvn package` + `exec:java` on the host; or two Java 21 images from one multi-stage `Dockerfile` (module jar + dependencies on the classpath, no fat jar), run by `docker-compose.yml`, not yet run end-to-end | [ADR-0034](adr/0034-docker-compose-kraft-java21.md) |

---

## 11. Quality attributes

| Attribute | Target | Achieved | Evidence |
|---|---|---|---|
| Ingestion latency | Near-real-time | 1 s scheduler tick + ≤500 ms poll + one write and one commit per record → **about 1–2 s end to end** (estimated from the loop timings, not measured) | `NewsProducer` 1 s tick; `poll(Duration.ofMillis(500))` |
| Serving latency | < 100 ms point read | Met: single-partition CQL read | Data model [§6.3](#63-physical-tables-and-the-queries-they-serve) |
| Durability | No loss once in Kafka | Met across restarts and Cassandra outages; **deliberately not met for records that can't be decoded** (logged and skipped) | [§7.2](#72-where-the-guarantee-breaks-failed-records) |
| Availability | Best-effort, dev-grade | Single node everywhere, RF=1 | [§9.1](#91-today) |
| Upstream cost | Minimise API calls | Met — CSV cache + key rotation | [ADR-0011](adr/0011-api-key-pool-rotation.md), [ADR-0012](adr/0012-csv-local-cache-tier.md) |
| Operability | — | **Weak**: no metrics, no health checks, manual startup | [ADR-0023](adr/0023-observability-stack.md) |
| Evolvability | — | **Adequate on the wire**: one shared codec and golden field-name tests, but no schema registry or versioning | [ADR-0031](adr/0031-shared-module-owns-wire-codec.md); [ADR-0019](adr/0019-avro-and-schema-registry.md) if needed |

---

## 12. Known limitations

> **Update (ADR-0026, ADR-0029, ADR-0031):** Spark has been removed in favour of plain
> Kafka consumers, both modules moved to Java 21, and the build became a parent POM with
> a shared `imdb-common`. Items this section originally listed as current bugs are marked
> **resolved** below. Since 2026-09-30, §1–11 above also describe the current system.

**Resolved:**

- ~~Restart loses data~~ — **fixed.** The plain-consumer rewrite commits the Kafka
  offset only after a successful Cassandra write, so a restart replays rather than
  skips. → [ADR-0026](adr/0026-replace-spark-with-plain-kafka-consumers.md)
- ~~Both consumers share one checkpoint directory~~ — **moot.** No checkpoint
  directories exist once Spark is gone.
- ~~Driver-side writes cap throughput at one~~ — **the specific design flaw is gone**
  (no more `rdd.collect()`); real write parallelism still requires more topic
  partitions plus more consumer instances, which is now a config change, not a
  redesign.
- ~~Spark 1.6.2 / Scala 2.10 / Kafka 0.8 client are all end-of-life~~ — **fixed.**
  Spark removed entirely; both modules now share one Kafka client (4.0.2 since the security patch; 4.0.0 at the time).
  → [ADR-0026](adr/0026-replace-spark-with-plain-kafka-consumers.md), [ADR-0029](adr/0029-java-21-and-dependency-refresh.md)
- ~~`processBody` uses a `List` for stopword lookup~~ — **fixed**, now a `HashSet`;
  a failed load now fails startup instead of silently enriching against nothing.
- ~~Kafka producer duplicates records on retry~~ (noted in ADR-0003) — **fixed**,
  `enable.idempotence=true` is now set.
- ~~`AppConfig.getInt` throws on a malformed value~~ (noted in ADR-0013) — **fixed**,
  falls back to the default in both copies.
- ~~Wire contract has no shared definition; `AppConfig` duplicated~~ — **fixed**, a
  field rename on one side used to compile, deploy, and silently fail every record on
  the other. Both sides now use one codec in `imdb-common`, and there's one `AppConfig`.
  → [ADR-0024](adr/0024-parent-pom-and-shared-module.md), [ADR-0031](adr/0031-shared-module-owns-wire-codec.md)
- ~~Stray CSV artifacts outside the `actor/ movie/ movie_actor/` convention~~ —
  **fixed**. The prune steps used to write side copies (`*_v2.csv`,
  `mostPopularCelebs2.csv`) that had to be renamed by hand, and paths were hardcoded
  in six classes. The producer's CSV paths now all come from `util.CsvPaths`
  (config-driven), seed and prune writes replace files atomically via
  `util.CsvFiles`, and the strays are gone. Still open: `addActorToFile()` appends
  one row directly, without a temp file. Cache-tier context:
  [ADR-0012](adr/0012-csv-local-cache-tier.md)
- ~~Failed records are skipped, not retried~~ — **fixed**. A failed record used to be
  left uncommitted while the next success in its partition committed past it, so
  Cassandra outages lost data. `CommitAfterWriteLoop` now rewinds, pauses and retries on
  Cassandra errors, and skips only records that can't be decoded.
  → [§7.2](#72-where-the-guarantee-breaks-failed-records)

**Remaining**, ordered by impact:

1. **No "news by actor" query path.** `newsTable` is keyed by article ID only.
   → [§6.3](#63-physical-tables-and-the-queries-they-serve)
2. **The Cassandra driver is still the EOL 3.x line.** `cassandra-driver-core:3.11.5`
   was deliberately not bumped alongside ADR-0029 — the current DataStax driver 4.x is
   a full API rewrite, not a version bump. → [ADR-0030](adr/0030-datastax-driver-4-migration.md)
3. **Rate-limit detection is a body heuristic**, and **mutable static API-key state**
   in `ImdbApiClient`/`ApiKeyRotator` — both apply to the imdb8 client, which
   [ADR-0027](adr/0027-tmdb-as-sole-data-provider.md) retires outright, so neither is
   being hardened in place. → [ADR-0011](adr/0011-api-key-pool-rotation.md)
4. **Poison records exist only in the log.** A record that can't be decoded is logged
   and deliberately skipped. There's no dead-letter topic to inspect or replay it from.
   → [§7.2](#72-where-the-guarantee-breaks-failed-records), [ADR-0020](adr/0020-dead-letter-topic.md)
5. **No integration tests.** Unit tests cover the wire format, CSV writes and the
   consumer commit/retry loop; nothing runs against a real Kafka or Cassandra yet.
6. **`SimpleStrategy` RF=1** — no replication, single point of data loss.

---

## 13. Target architecture

The proposed ADRs (0018–0024) compose into this. Nothing below is implemented, except
[0024](adr/0024-parent-pom-and-shared-module.md) (parent POM + `imdb-common`), which was
built on 2026-09-28 as amended by [0031](adr/0031-shared-module-owns-wire-codec.md).

```mermaid
graph TB
    API["IMDb API"]

    subgraph ing["Ingestion"]
        PROD["kafka-producer<br/>+ Avro serializer"]
    end

    subgraph plat["Streaming platform"]
        SR["Schema Registry"]
        TA["ActorTopic (Avro)"]
        TN["NewsTopic (Avro)"]
        DLQ["DeadLetterTopic"]
    end

    subgraph proc["stream-processor · Spark 3.5"]
        SS["Structured Streaming<br/>foreachBatch → Cassandra<br/>offsets in checkpoint"]
    end

    subgraph serve["Serving"]
        CASS[("Cassandra<br/>RF=3, NetworkTopologyStrategy<br/>+ news_by_actor")]
        REST["Read API<br/>(Spring Boot)"]
    end

    subgraph agentic["Agentic enrichment · async, out-of-band"]
        AGT["NewsEnrichmentConsumer<br/>plain KafkaConsumer loop"]
        CACHE[("news_enrichment_cache<br/>hash → decision")]
        LLM["LLM provider<br/>tool calls: get_actor_context,<br/>propose_enrichment"]
        VAL["Validator<br/>schema + confidence gate"]
        ENR[("news_enrichment<br/>entities, sentiment,<br/>category, summary")]
    end

    subgraph obs["Observability"]
        PROM["Prometheus"]
        GRAF["Grafana"]
    end

    API --> PROD
    PROD -.->|"register/validate"| SR
    PROD --> TA
    PROD --> TN
    TA --> SS
    TN --> SS
    SS -.->|"register/validate"| SR
    SS -->|"unparseable / failed"| DLQ
    SS --> CASS
    CASS --> REST
    TN -.->|"independent consumer<br/>(does not block SS)"| AGT
    AGT -->|"cache lookup"| CACHE
    AGT -->|"cache miss only"| LLM
    LLM --> VAL
    VAL -->|"accepted"| ENR
    VAL -->|"rejected / low confidence"| DLQ
    AGT -.->|"cost, queue depth"| PROM
    PROD -.->|"metrics"| PROM
    SS -.->|"metrics"| PROM
    CASS -.->|"JMX exporter"| PROM
    PROM --> GRAF

    style plat fill:#eaf4ea,stroke:#4a8f4a
    style proc fill:#eef6ff,stroke:#4a7fb5
    style serve fill:#fdeef4,stroke:#b5527f
    style agentic fill:#fff4e6,stroke:#d68910
    style obs fill:#f5f5f5,stroke:#999
```

| ADR | Change | Supersedes |
|---|---|---|
| [0018](adr/0018-migrate-to-structured-streaming.md) | Spark 3.5 Structured Streaming, offsets in checkpoint, `foreachBatch` writes | 0006, 0007, 0010 |
| [0019](adr/0019-avro-and-schema-registry.md) | Avro + Confluent Schema Registry | 0005 |
| [0020](adr/0020-dead-letter-topic.md) | Dead-letter topic for poison records | — |
| [0021](adr/0021-docker-compose-local-environment.md) | Docker Compose for the whole stack | — |
| [0022](adr/0022-read-api-over-cassandra.md) | Spring Boot read API | — |
| [0023](adr/0023-observability-stack.md) | Prometheus + Grafana + JMX exporters | — |
| [0024](adr/0024-parent-pom-and-shared-module.md) | Parent POM + shared `common` module | 0016 |
| [0025](adr/0025-llm-news-enrichment-agent.md) | LLM enrichment agent, async, cache-gated for replay safety | 0015 (as primary tagging mechanism) |

Sequencing rationale: **0024 → 0018 → 0019** is the critical path. The parent POM is
needed to manage the Spark upgrade's dependency convergence; Structured Streaming is
needed before Avro, because the `from_avro` integration only exists in the Spark 3.x
SQL API. 0020, 0021, 0023 are independent and can land at any point. 0022 should wait for
0018, since it is the first thing that will expose the restart-gap bug to real users.

**0025 is deliberately drawn as its own subgraph, off to the side of the critical path.**
It reads from `NewsTopic` independently of the Structured Streaming consumer, so it has
no dependency on 0018 and does not sit on the path to anything else — a failure or a cost
overrun in enrichment cannot affect ingestion or serving. It should still not ship before
at least the cost/queue-depth slice of 0023, since unmetered LLM spend is its top
operational risk, and 0024 first avoids yet another copy of `AppConfig` and the wire
contract. See 0025's own **Alternatives considered** for why a local NER model or a
nightly batch job may be the more defensible first cut rather than the standing consumer
drawn here.

---

## 14. The v2 redesign (proposed, full rewrite)

> **Supersession note.** This section reflects a decision made after §13 was written: the
> project stays personal and non-commercial, at a confirmed small scale. That changes what
> "target" means. §13's Structured Streaming migration ([0018](adr/0018-migrate-to-structured-streaming.md))
> and the async enrichment agent ([0025](adr/0025-llm-news-enrichment-agent.md)) are
> **superseded** by this section — they were sized for a distributed workload and a
> commercial-scale agent that this project no longer plans to build. §13's other items —
> [0019](adr/0019-avro-and-schema-registry.md) (now lower priority), [0020](adr/0020-dead-letter-topic.md),
> [0021](adr/0021-docker-compose-local-environment.md), [0022](adr/0022-read-api-over-cassandra.md),
> [0023](adr/0023-observability-stack.md), [0024](adr/0024-parent-pom-and-shared-module.md) —
> are unaffected in spirit, though several (0022, 0024) get easier once §14 lands, since
> Spark's dependency conflicts and the old provider's schema disappear with it.

### 14.1 Why this version instead of §13's

Three findings, reached over the course of confirming this project's actual scope, made
§13's path the wrong one to keep pursuing:

1. **Spark was never doing distributed work** ([0010](adr/0010-driver-side-cassandra-writes.md)
   already conceded this), and the one thing that was going to justify keeping it —
   stateful/windowed enrichment — is now itself scoped down to a single synchronous call
   per article. Upgrading a dependency for a workload that no longer exists is the wrong
   move; removing it is.
2. **The unofficial provider (`imdb8.p.rapidapi.com`) shouldn't be depended on at any
   scale**, not because of cost, but legitimacy — a properly-documented, non-commercial-licensed
   alternative (TMDB) exists and covers the same ground.
3. **The async, cache-gated, budget-tracked agent design in
   [0025](adr/0025-llm-news-enrichment-agent.md) was sized for commercial volume and
   commercial stakes this project explicitly decided against.** At a dozen or two
   articles a day, that machinery is pure overhead.

### 14.2 Target diagram

```mermaid
graph TB
    subgraph weekly["WEEKLY: actor index refresh — not the daily hot path"]
        TMDBPOP["TMDB /person/popular<br/>(paginated)"]
        TMDBDET["/person/{id}<br/>birthday, bio"]
        TMDBCRED["/person/{id}/combined_credits<br/>known_for"]
        TMDBEXT["/person/{id}/external_ids<br/>imdb nm… id"]
    end

    subgraph daily["DAILY: local filter — zero API calls"]
        QUERY["SELECT * FROM actors<br/>WHERE month(birthday)=today<br/>AND day(birthday)=today"]
    end

    subgraph kafka["Kafka"]
        AT["ActorTopic"]
        NT["NewsTopic"]
    end

    subgraph consumers["Plain Kafka consumers — no Spark"]
        AC["ActorConsumer<br/>upsert only"]
        NC["NewsConsumer<br/>+ inline agent call per article"]
    end

    NEWSAPI["General news search API<br/>(queried by actor name)"]
    AGENT["LLM agent<br/>in: actor context + article<br/>out: is_relevant, summary,<br/>sentiment, category"]

    CASS[("Cassandra<br/>actors, news")]

    TMDBPOP --> TMDBDET --> TMDBCRED --> TMDBEXT --> CASS
    CASS --> QUERY
    QUERY --> AT
    QUERY --> NEWSAPI --> NT
    AT --> AC --> CASS
    NT --> NC
    NC --> AGENT --> NC
    NC -->|"relevant only"| CASS

    style weekly fill:#eef6ff,stroke:#4a7fb5
    style daily fill:#eaf4ea,stroke:#4a8f4a
    style consumers fill:#fff4e6,stroke:#d68910
```

### 14.3 What changes, by ADR

| ADR | Change | Supersedes |
|---|---|---|
| [0026](adr/0026-replace-spark-with-plain-kafka-consumers.md) | Replace Spark with two plain `KafkaConsumer` loops; commit offsets only after a successful write — closes the restart-data-loss gap as a side effect | 0006, 0007, 0010, 0018 |
| [0027](adr/0027-tmdb-as-sole-data-provider.md) | TMDB as sole metadata provider; weekly-refreshed Cassandra-backed actor index replaces the daily "born today" API call and the CSV cache tier | 0011, 0012 |
| [0028](adr/0028-general-news-api-with-inline-relevance-agent.md) | General news API + one synchronous LLM call per article, inline in `NewsConsumer` — disambiguation and enrichment in one pass, no separate agent process | 0015, 0025 |

### 14.4 What this resolves, and what it deliberately doesn't

**Resolves:**
- The restart-data-loss gap ([§7.2](#72-where-the-guarantee-breaks-restart)) — via a
  modern consumer group's commit-after-write, not a Spark checkpoint fix.
- The shared-checkpoint-directory bug ([§12](#12-known-limitations), item 2) — there are
  no checkpoint directories once Spark is gone.
- Dependence on an unofficial, questionably-licensed data reseller.
- The `actors.max=6` ceiling, which was a cost artifact of a monthly-quota provider that
  no longer applies once metadata comes from a periodically-refreshed local index.
- [ADR-0015](adr/0015-frequency-based-tag-extraction.md)'s documented tagging failure
  (multi-word entities, generic-word dominance) — resolved as a side effect of the agent
  solving disambiguation, not as a separate initiative.

**Deliberately doesn't resolve, by design:**
- **The agent's non-determinism is not made reproducible.** No cache table is
  introduced; a replay may reprocess an article with a slightly different summary. This
  is accepted, not overlooked — see [0028](adr/0028-general-news-api-with-inline-relevance-agent.md)'s
  Consequences.
- **The LLM call can block `NewsConsumer`.** No async decoupling exists for it — a
  deliberate trade against the confirmed low volume, reintroducing at small scale the
  coupling [ADR-0003](adr/0003-kafka-as-ingestion-buffer.md) otherwise avoids.
- **No dead-letter routing for rejected articles** — a relevance rejection is a correct
  outcome, not a failure, so it isn't mixed into [ADR-0020](adr/0020-dead-letter-topic.md)'s
  path.
- **Coverage narrows** to "popular enough to be in TMDB's indexed population," not
  "everyone in IMDb with a birthday today" — an accepted trade at trivia/personal scope.

### 14.5 Sequencing

**0026 → 0027 and 0028 (order between the latter two doesn't matter).** Dropping Spark
has no dependency on the provider swap and fixes a real correctness bug on its own — it's
worth doing even in isolation. 0027 and 0028 depend on each other only loosely (0028
needs the `actors` table 0027 populates for agent context, but both can be built in
parallel and wired together last). [ADR-0024](adr/0024-parent-pom-and-shared-module.md)
becomes strictly easier once 0026 lands and is worth doing alongside it, not after.
[ADR-0022](adr/0022-read-api-over-cassandra.md) should wait for this section's items to
land, since it would otherwise be built against a data model and a consumer design about
to be replaced.

### 14.6 Revision after the data-source spike (proposed, 2026-09-28)

A spike on 2026-09-28 tested the data sources that §14.2 relies on, and found that its
starting point doesn't hold: **actors born today are almost never in today's news**. None
of the 266 actors born on 28 September appeared in 67 current articles from ten
entertainment feeds. The free per-actor search that could have filled the gap turned out
to be unusable: GDELT's DOC API refused 8 of 9 queries (HTTP 429), and NewsAPI.org's free
tier is development-only. TMDB's `popularity` also turned out to measure trends rather than
notability: only 7 of those 266 actors are in its top 5,000.

Two new records revise §14.2 and §14.3. Both are proposed; nothing below is implemented.

| ADR | Change | Replaces, from §14.3 |
|---|---|---|
| [0032](adr/0032-wikidata-actor-index.md) | Actor index and birthdays from **Wikidata** (CC0, no key), ranked by sitelinks, published to a compacted `ActorTopic`; `actors_by_birthday` makes "born today" a local read | [0027](adr/0027-tmdb-as-sole-data-provider.md) as the source of truth. TMDB is kept only as optional enrichment via `tmdbId` |
| [0033](adr/0033-news-first-rss-ingestion.md) | **News-first**: `FeedPoller` polls entertainment RSS every 15 min into `NewsTopic`; `NewsMatcher` matches every article against the whole index and writes `news_by_actor`. The birthday view becomes a read over the collected history | [0028](adr/0028-general-news-api-with-inline-relevance-agent.md)'s per-actor search, [0014](adr/0014-wall-clock-news-replay-scheduler.md)'s replay scheduler, and [0015](adr/0015-frequency-based-tag-extraction.md)'s tags. The LLM call is **deferred**, not rejected |

```
 IndexSync  (daily)   ──▶ ActorTopic (compacted, key = nm id) ──▶ ActorConsumer ──▶ actors, actors_by_birthday
   Wikidata SPARQL                          │
                                            └── name index ─────────┐
 FeedPoller (15 min)  ──▶ NewsTopic  (key = link hash)      ──▶ NewsMatcher   ──▶ news, news_by_actor
   entertainment RSS
```

**What it changes in scaling terms:** every external call now scales with the number of
*sources* (one Wikidata sync, N feeds), not the number of actors. More actors is a
threshold setting (`index.minSitelinks`). More news means more feeds, more `NewsTopic`
partitions and more `NewsMatcher` instances. The one algorithmic step needed later is a
multi-pattern matcher (e.g. Aho-Corasick) once the index outgrows one regex per name.

**What it gives up:** a cold start (the birthday view fills in as history builds up over
weeks), coverage limited to the chosen English-language feeds, name-only matching (no
aliases, no telling apart people who share a name, and one-word names skipped in v1), and
filmographies until a later decision brings them back.

**Sequencing:** Docker Compose ([0021](adr/0021-docker-compose-local-environment.md)) first,
since everything after it needs a local Kafka and Cassandra. Then 0032 (`IndexSync` +
`ActorConsumer`), then 0033 (`FeedPoller`, then `NewsMatcher`). The imdb8 clients and the
CSV tier are removed last, once nothing reads them.

**Status (2026-09-30):** Docker Compose is written ([0034](adr/0034-docker-compose-kraft-java21.md)),
and 0032 is built as amended by [0035](adr/0035-qlever-for-the-actor-index.md). Wikidata's
own query service couldn't return the index (the full query and the per-month fallback
both came back truncated after 60 s), so `IndexSync` queries QLever instead: one query
returns about 79k actors in 6–13 s. Neither has been run end-to-end against Kafka and
Cassandra yet. `NewsProducer` still selects actors the old way until 0033 replaces it.
