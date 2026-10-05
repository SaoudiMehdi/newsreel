# Global Architecture

> Status: reflects the code on `develop` as of 2026-09-30.
> Every numbered decision below links to the ADR that records it. See [`docs/adr/`](adr/README.md).

> **Sections 1–12 describe the system as built on `develop`**: news-first ingestion (the
> actor index from Wikidata via QLever, news from RSS feeds, matched locally), plain Kafka
> consumers (Spark was removed by [ADR-0026](adr/0026-replace-spark-with-plain-kafka-consumers.md)),
> Java 21, and a parent POM with a shared `imdb-common` module. None of it has run end to
> end yet (see §12). **§13 and §14 are the proposals it grew out of.** §14.6 is the
> revision that got built; §13's Structured Streaming / Avro path is superseded in part by
> §14.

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
| **Reference data** | The actor index: names, birth dates, notability | Days to months | Read-heavy, point lookups by ID and by birthday |
| **Event data** | News articles, published continuously | Minutes | Append-only, read by actor and by time |

The sources shape the design as much as the data does:

1. **They are pull-only.** Neither Wikidata nor an RSS feed pushes changes. "Real-time" is a
   poller: every 15 minutes for feeds, daily for the index.
2. **They can't be queried per actor at scale.** The original provider (imdb8 on RapidAPI)
   was metered per request, and free per-actor news search was rate-limited or
   development-only. So both sources are pulled **in bulk**, and the actor link is made
   locally ([ADR-0033](adr/0033-news-first-rss-ingestion.md)).
3. **They fail quietly.** Wikidata's own query service answers HTTP 200 with a truncated
   body on timeout, and feeds move, block bots or go away. Responses are validated as a
   whole, and one failing feed doesn't stop the others
   ([ADR-0035](adr/0035-qlever-for-the-actor-index.md), [ADR-0036](adr/0036-feedpoller-and-newsmatcher.md)).

### 1.2 The forces

| Force | Consequence for the design |
|---|---|
| Fetching is the expensive, fragile part | Fetch once, keep it in a durable, replayable log, fan out to consumers |
| Cost must not grow with the number of actors | Pull sources in bulk; match actors locally, against an in-memory index |
| News arrives as a stream, the index as a daily snapshot | Two ingestion paths, one log, one storage layer |
| Readers want "news for actor X" and "born today", fast | Serving store indexed by access pattern: `news_by_actor`, `actors_by_birthday` |
| A failure downstream must not lose fetched data | Ingestion and processing decoupled by Kafka; offsets committed only after the write |

### 1.3 Why *these* components

**Why a log (Kafka) and not direct HTTP → database?**
Matching and storage are the parts most likely to break (bad parse, Cassandra down, a bug
in the matcher). A durable log means a crash in the processing layer costs a replay, not a
re-fetch, and a grown index can re-match the articles still in `NewsTopic`. The compacted
`ActorTopic` goes further: it *is* the actor index, so Cassandra can be rebuilt from it.
It also decouples deployment: producers and consumers restart independently.
→ [ADR-0003](adr/0003-kafka-as-ingestion-buffer.md), [ADR-0032](adr/0032-wikidata-actor-index.md)

**Why plain Kafka consumers and not a stream processor?**
The processing is per-record and stateless, apart from an in-memory name index rebuilt
from Kafka: parse, match, upsert. There are no windows, joins or aggregations. Spark was
originally picked for enrichment work that might need them
([ADR-0006](adr/0006-spark-streaming-dstream-api.md)), but it ran in `local[*]` and
collected every batch to the driver, so it did no distributed work while adding a
restart-data-loss bug and an end-of-life dependency stack. A `KafkaConsumer` loop per topic
in a consumer group already gives what's needed: parallelism across partitions, offsets
committed after the write, and scale-out by adding instances. If stateful processing is
ever needed, Kafka Streams is the next step, not a cluster framework.
→ [ADR-0026](adr/0026-replace-spark-with-plain-kafka-consumers.md) (supersedes 0006, 0007, 0010 and 0018)

**Why Cassandra and not PostgreSQL?**
The serving workload is "everything in one partition": an actor's news, newest first, or
the actors born on a day, most notable first. Writes are idempotent upserts keyed by IMDb
id or article hash, which is Cassandra's happy path: no unique-constraint contention, and
a replay of the same Kafka record produces the same rows. This is what lets the pipeline
rely on at-least-once delivery instead of transactional exactly-once. (`ActorConsumer` does
one read before each write, to clean up `actors_by_birthday`; it's a single-partition read.)
→ [ADR-0008](adr/0008-cassandra-query-first-data-model.md), [ADR-0009](adr/0009-at-least-once-with-idempotent-upserts.md)

**Why no batch layer?**
A batch layer exists to recompute views from an immutable master dataset. Here, the
compacted `ActorTopic` and `NewsTopic`'s retention window already are the replayable
record, and the index is re-pulled in full every day anyway. A batch layer would add a
second code path computing the same views.
→ [ADR-0002](adr/0002-kappa-architecture.md)

### 1.4 Explicit non-goals

- **Not a full IMDb mirror.** Coverage is deliberately narrow: notable actors (Wikidata,
  ≥5 sitelinks) and the news that mentions them in a handful of entertainment feeds.
- **Not multi-tenant, not authenticated.** The read API and page
  ([ADR-0043](adr/0043-read-api-and-page.md)) have no authentication and are published on
  localhost only; exposing them is a separate decision.
- **Not exactly-once.** See [§7](#7-delivery-semantics-and-correctness); this is a
  deliberate trade, not an oversight.
- **Not "about", only "mentions".** An article is linked to every indexed actor whose full
  name it contains; relevance judgement is deferred ([ADR-0028](adr/0028-general-news-api-with-inline-relevance-agent.md)).

---

## 2. System context (C4 level 1)

```mermaid
graph LR
    subgraph external["External (public, no key)"]
        WD["Wikidata<br/>via QLever SPARQL"]
        RSS["Entertainment<br/>RSS / Atom feeds"]
    end

    subgraph system["IMDb Streaming Pipeline"]
        P["Ingestion<br/>(kafka-producer)"]
        K["Event log<br/>(Apache Kafka)"]
        S["Matching + storage<br/>(stream-processor)"]
        C[("Serving store<br/>(Apache Cassandra)")]
    end

    CONS["Downstream consumers<br/>(future REST API, BI, notebooks)"]

    WD -->|"HTTPS · SPARQL JSON, daily"| P
    RSS -->|"HTTPS · XML, every 15 min"| P
    P -->|"produce · JSON"| K
    K -->|"consume · JSON"| S
    S -->|"CQL upsert"| C
    C -->|"CQL partition read"| CONS

    style external fill:#f5f5f5,stroke:#999
    style system fill:#eef6ff,stroke:#4a7fb5
```

| Actor / system | Relationship | Notes |
|---|---|---|
| Wikidata (via QLever) | Upstream, pulled daily | One query for the whole index; a research service with no uptime guarantee ([ADR-0035](adr/0035-qlever-for-the-actor-index.md)) |
| Entertainment feeds | Upstream, polled every 15 min | Conditional GET; the list is configuration and needs curating ([ADR-0036](adr/0036-feedpoller-and-newsmatcher.md)) |
| Downstream consumers | Read Cassandra directly today | No API layer yet |
| Operator | Runs each process manually, or the whole stack with `docker compose up` | Compose is local dev tooling, not orchestration ([ADR-0021](adr/0021-docker-compose-local-environment.md), [ADR-0034](adr/0034-docker-compose-kraft-java21.md)) |

---

## 3. Containers (C4 level 2)

```mermaid
graph TB
    WD["Wikidata<br/>(via QLever SPARQL)"]
    RSS["Entertainment RSS / Atom feeds"]

    subgraph ingest["kafka-producer"]
        IS["IndexSync<br/>(daily job)"]
        PA["ProducerApplication → FeedPoller<br/>(long-running, every 15 min)"]
    end

    subgraph kafka["Apache Kafka"]
        TA["ActorTopic (compacted)<br/>key = IMDb id"]
        TN["NewsTopic<br/>key = SHA-256(link)"]
    end

    subgraph proc["stream-processor"]
        ASC["ActorConsumer<br/>KafkaConsumer"]
        NM["NewsMatcher<br/>KafkaConsumer + in-memory name index"]
        INIT["SchemaInitializer<br/>(one-off)"]
    end

    CASS[("Cassandra<br/>imdb_keyspace2")]

    WD -->|"HTTPS, one query"| IS
    RSS -->|"HTTPS, conditional GET"| PA
    IS -->|"produce"| TA
    PA -->|"produce"| TN
    TA -->|"poll · commit after write"| ASC
    TA -->|"replay from start, no group"| NM
    TN -->|"poll · commit after write"| NM
    ASC -->|"actors, actors_by_birthday"| CASS
    NM -->|"news, news_by_actor"| CASS
    INIT -->|"DDL + CQL"| CASS

    style ingest fill:#fff4e6,stroke:#d68910
    style kafka fill:#eaf4ea,stroke:#4a8f4a
    style proc fill:#eef6ff,stroke:#4a7fb5
```

### Container responsibilities

| Container | Deployable | Responsibility | Decisions |
|---|---|---|---|
| `kafka-producer` (index) | `IndexSync` | Daily: one SPARQL query to QLever (live Wikidata) → about 79.7k actors → compacted `ActorTopic` | [ADR-0032](adr/0032-wikidata-actor-index.md), [ADR-0035](adr/0035-qlever-for-the-actor-index.md) |
| `kafka-producer` | `ProducerApplication` (`FeedPoller`, `IndexScheduler`) | Poll the entertainment feeds every 15 min; publish each new article to `NewsTopic`. Re-run `IndexSync` daily at 04:00 UTC, with retries | [ADR-0033](adr/0033-news-first-rss-ingestion.md), [ADR-0036](adr/0036-feedpoller-and-newsmatcher.md), [ADR-0041](adr/0041-daily-index-refresh-in-the-producer.md) |
| Kafka | external | Durable, replayable log; `ActorTopic` compacted so it *is* the actor index | [ADR-0003](adr/0003-kafka-as-ingestion-buffer.md), [ADR-0004](adr/0004-topic-per-entity-keyed-by-id.md), [ADR-0032](adr/0032-wikidata-actor-index.md) |
| `stream-processor` | `ActorConsumer` | `ActorTopic` → `actors`, `actors_by_birthday`; consumer group `imdb-actor-consumer` | [ADR-0026](adr/0026-replace-spark-with-plain-kafka-consumers.md), [ADR-0035](adr/0035-qlever-for-the-actor-index.md) |
| `stream-processor` | `NewsMatcher` | `NewsTopic` → match against the actor index → `news`, `news_by_actor`; consumer group `imdb-news-matcher` | [ADR-0033](adr/0033-news-first-rss-ingestion.md), [ADR-0036](adr/0036-feedpoller-and-newsmatcher.md) |
| `read-api` | `ReadApiApplication` (Spring Boot 4.1) | Read-only JSON, the "Born Today" page and the Dead letters page (`DeadLetterTopic`, ADR-0044) on `127.0.0.1:8080`, `/health` via Actuator: `actors_by_birthday` + `news_by_actor` (+ `actors`, `news`), single-partition reads only, typed once | [ADR-0043](adr/0043-read-api-and-page.md) |
| `stream-processor` (setup) | `cassandra.SchemaInitializer` | Keyspace + tables (adding new columns to existing tables); no seed data ([ADR-0037](adr/0037-remove-imdb8-and-csv-seed-tier.md)) | [ADR-0008](adr/0008-cassandra-query-first-data-model.md) |
| Cassandra | external | Serving store | [ADR-0008](adr/0008-cassandra-query-first-data-model.md) |

The build is a Maven multi-module project: a root parent POM that manages every
dependency version, and a shared `imdb-common` module that owns the Kafka wire contract
(the `Actor` and `Article` models, their JSON codec, the field-name constants, the topic
names) and the one `AppConfig`. The producers serialise with `toJson()` and the consumers
parse with `fromJson()`, so both sides use the same code. This replaces the standalone
modules of [ADR-0016](adr/0016-standalone-maven-modules.md). It was proposed in
[ADR-0024](adr/0024-parent-pom-and-shared-module.md) and built as amended by
[ADR-0031](adr/0031-shared-module-owns-wire-codec.md).

---

## 4. Components (C4 level 3)

### 4.1 kafka-producer

```
IndexSync (once at install; then     ProducerApplication ──▶ FeedPoller (own thread + shutdown hook)
  daily via IndexScheduler, a thread                     └─▶ IndexScheduler (own thread): IndexSync.sync()
  in ProducerApplication, ADR-0041)                          daily at index.syncTimeUtc, 3 retries 60 min apart
  │                                                               │  every news.pollMinutes (15):
  ├─▶ WikidataActorQuery (QLever SPARQL)                          ├─▶ FeedFetcher   conditional GET per feed
  ├─▶ SparqlClient ──HTTPS──▶ qlever.dev                          ├─▶ FeedParser    RSS 2.0 / Atom → Article
  ├─▶ ActorIndexParser  reject truncated / inconsistent           ├─▶ SeenArticles  skip already-published ids
  └─▶ KafkaProducers ──▶ ActorTopic (compacted)                   └─▶ KafkaProducers ──▶ NewsTopic
```

| Component | File | Role |
|---|---|---|
| `IndexSync`, `index/*` | `IndexSync.java`, `index/` | `WikidataActorQuery` (QLever SPARQL, `en` then `mul` label), `SparqlClient` (JDK HTTP), `ActorIndexParser` (streams the response row by row, so ~80k actors parse in ~48 MB of heap instead of 512 MB; rejects truncated or inconsistent responses as a whole); `ActorTopicSnapshot` + `IndexDelta` (publish only new or changed actors, and tombstones for those who left, with a 5% mass-removal guard, [ADR-0042](adr/0042-delta-index-sync.md)); `--full` republishes everything, `--dry-run` runs without Kafka |
| `FeedPoller`, `feed/*` | `FeedPoller.java`, `feed/` | `FeedFetcher` (ETag / Last-Modified), `FeedParser` (RSS + Atom, XXE-safe, HTML stripped, weekday-tolerant dates), `SeenArticles` (last 20k ids); `--once --dry-run` without Kafka |
| `KafkaProducers` | `KafkaProducers.java` | The one producer configuration: `acks=all`, idempotent |
| `AppConfig`, `Actor`, `Article`, `Topics` | `imdb-common` | Shared config loader and wire contract, see §4.3 |

### 4.2 stream-processor

```
ActorConsumer / NewsMatcher   (main + JVM shutdown hook → shutdown() → consumer.wakeup())
    │
    ├─ KafkaConsumer(group.id, enable.auto.commit=false, auto.offset.reset=earliest)
    ├─ [NewsMatcher only] ActorIndexLoader: replay ActorTopic (no group) → NameIndex; wait until ready
    ├─ CassandraConnector.connectdb() ─▶ Session.prepare(INSERT …)
    └─ CommitAfterWriteLoop: poll(500 ms)                ← consumer/CommitAfterWriteLoop.java
         └─ per record: Actor/Article.fromJson()       ← imdb-common codec (ADR-0031)
                        ActorConsumer: read previous → fix actors_by_birthday → upsert actors last
                        NewsMatcher:   NameIndex.match(title) ∪ match(summary) → write if any
                        commitSync(offset + 1)          ← only after the write (ADR-0026)
                        on DriverException: seek back + pause + backoff, retry (§7.2)
```

| Component | File | Role |
|---|---|---|
| `ActorConsumer` | `ActorConsumer.java` | `ActorTopic` → `actors` (only the fields a record carries) and `actors_by_birthday` (stale row deleted on change) |
| `NewsMatcher` | `NewsMatcher.java` | `NewsTopic` → match against the whole index → `news`, `news_by_actor`; unmatched articles not stored |
| `NameIndex`, `Tokens` | `matcher/` | Names → IMDb ids; every run of 2–6 consecutive tokens is looked up, so the cost grows with the article, not the ~78k names ([ADR-0036](adr/0036-feedpoller-and-newsmatcher.md)) |
| `RoleClassifier` | `matcher/` | Labels each match `subject` (named in the title) or `mentioned` (summary only); of several matched actors with the same name, keeps the one with most sitelinks ([ADR-0039](adr/0039-free-rule-based-role-classifier.md)) |
| `ActorIndexLoader` | `matcher/ActorIndexLoader.java` | Replays the compacted `ActorTopic` into `NameIndex`, signals ready when caught up, then applies updates and tombstones |
| `CommitAfterWriteLoop` | `consumer/CommitAfterWriteLoop.java` | Shared poll → handle → commit loop: retry transient; dead-letter, then skip, poison (§7.2) |
| `KafkaDeadLetters`, `DeadLetterEnvelope` | `consumer/` | Publish an unprocessable record to `DeadLetterTopic` with its origin and error, acknowledged before the loop commits past it ([ADR-0044](adr/0044-dead-letter-topic.md)) |
| `DeadLetterReplayer` | `DeadLetterReplayer.java` | On demand: re-publish dead letters to their original topic (`--topic`, `--since`, `--dry-run`) |
| `CassandraConnector` | `cassandra/CassandraConnector.java` | `AutoCloseable` wrapper over `Cluster`/`Session`; owns the `cassandra.keyspace` setting (validated, used by every statement) |
| `SchemaInitializer` | `cassandra/SchemaInitializer.java` | Sequences `KeyspaceCreator` → `TableCreator` |
| `KeyspaceCreator` | | `SimpleStrategy`, RF=1: single-node dev topology |
| `TableCreator`, `BirthdayKey` | `cassandra/` | `CREATE TABLE IF NOT EXISTS` for every table (adding new columns to an existing `actors`); `BirthdayKey` computes `actors_by_birthday` keys and stale rows |
| `AppConfig`, `Actor`, `Article`, `Topics` | `imdb-common` | Shared config loader and wire contract, see §4.3 |

### 4.3 imdb-common

| Component | File | Role |
|---|---|---|
| `AppConfig`, `EnvOverride` | `config/` | Classpath `config.properties` loader, fails fast in a static initialiser; any key can be overridden by an environment variable (`kafka.broker` → `KAFKA_BROKER`). Each deployable ships its own `config.properties`; this module ships none |
| `Actor`, `Article` | `model/*.java` | Wire models of `ActorTopic` and `NewsTopic`. `toJson()` is what the producers write; `fromJson()` is what the consumers read ([ADR-0005](adr/0005-json-wire-format.md)). |
| `ActorFields`, `ArticleFields` | `contract/*.java` | JSON field-name constants, used only by the codec |
| `Topics` | `contract/Topics.java` | Topic names: config key plus one shared default |
| `*WireFormatTest` | `src/test/…` | Round trips through the real codec, plus golden tests pinning the literal field names ([ADR-0031](adr/0031-shared-module-owns-wire-codec.md)) |

Its only dependency is `org.json`. Keep it small: a change here forces both deployables
to rebuild.

---

## 5. Runtime views

### 5.1 Actor index sync (daily)

The one-shot `index-sync` job builds the first index; after that, `IndexScheduler` inside
the producer runs the same sync every day at 04:00 UTC. A failed run is retried up to 3
times, an hour apart, and the existing index stays in use meanwhile
([ADR-0041](adr/0041-daily-index-refresh-in-the-producer.md)).

```mermaid
sequenceDiagram
    participant IS as IndexSync
    participant Q as QLever (Wikidata)
    participant K as Kafka
    participant AC as ActorConsumer
    participant CASS as Cassandra

    IS->>Q: one SPARQL query (actors, IMDb id, day-precision birth date, ≥5 sitelinks)
    Q-->>IS: ~79.7k rows + declared total
    Note over IS: reject the whole response if not complete JSON or row count ≠ declared total
    IS->>K: replay ActorTopic (no group): fingerprint per IMDb id
    Note over IS: delta: new/changed actors, ids that left (withheld if > 5% at once)
    loop each new or changed actor
        IS->>K: produce ActorTopic (compacted), key = IMDb id
    end
    loop each actor that left
        IS->>K: produce tombstone (key = IMDb id, value = null)
    end
    loop poll(500 ms)
        AC->>K: poll ActorTopic (group imdb-actor-consumer)
        AC->>CASS: read previous birthDate / sitelinks
        alt tombstone
            AC->>CASS: delete actors_by_birthday row, then actors row
        else actor
            AC->>CASS: delete stale actors_by_birthday row (if changed), insert new one
            AC->>CASS: upsert actors (last), only the fields the record carries
        end
        AC->>K: commitSync(offset + 1)
    end
```

A run publishes only what changed since the index already in `ActorTopic`, typically a
few hundred records instead of ~80k ([ADR-0042](adr/0042-delta-index-sync.md)); the first
run on an empty topic publishes everything. Compaction keeps the latest record per key and
drops tombstoned ones, and the upserts make a re-run idempotent
([ADR-0035](adr/0035-qlever-for-the-actor-index.md)).

### 5.2 News ingestion and matching (continuous)

```mermaid
sequenceDiagram
    participant FP as FeedPoller
    participant F as RSS / Atom feeds
    participant K as Kafka
    participant NM as NewsMatcher
    participant CASS as Cassandra

    loop every 15 min
        loop each feed
            FP->>F: GET (If-None-Match / If-Modified-Since)
            F-->>FP: 304, or the feed
            Note over FP: parse → Article; skip ids already published
            FP->>K: produce NewsTopic, key = SHA-256(link)
        end
    end

    Note over NM: at startup: replay ActorTopic into NameIndex, wait until caught up
    loop poll(500 ms)
        NM->>K: poll NewsTopic (group imdb-news-matcher)
        Note over NM: match(title) ∪ match(summary) → IMDb ids
        alt at least one actor
            NM->>CASS: insert news_by_actor (one row per actor), insert news
        end
        NM->>K: commitSync(offset + 1)
    end
```

A poll finds what the feeds published since the last one, so articles reach Kafka within
one interval. There is no schedule to replay: the wall-clock scheduler
([ADR-0014](adr/0014-wall-clock-news-replay-scheduler.md)) is gone
([ADR-0036](adr/0036-feedpoller-and-newsmatcher.md)).

### 5.3 One-off setup

```
SchemaInitializer
  └─ KeyspaceCreator   CREATE KEYSPACE <cassandra.keyspace, default imdb_keyspace2> (SimpleStrategy, RF=1)
  └─ TableCreator      actors (+ any missing columns), actors_by_birthday, news, news_by_actor
```

Each step opens and closes its own `CassandraConnector`. There is no seed data: the actor
index arrives through `IndexSync` and the news through `FeedPoller`, both via Kafka
([ADR-0037](adr/0037-remove-imdb8-and-csv-seed-tier.md)).

---

## 6. Data architecture

### 6.1 Tiers

| Tier | Store | Durability | Purpose |
|---|---|---|---|
| Sources | Wikidata (via QLever), entertainment RSS feeds | External, public | Actor index, news |
| Event log | Kafka: `ActorTopic` compacted, `NewsTopic` retention-bounded | Compacted / retention | The actor index itself; replay horizon for re-matching news |
| Serving | Cassandra `imdb_keyspace2` | RF=1 (dev) | Single-partition reads |

### 6.2 Logical model

```mermaid
erDiagram
    ACTOR ||--o{ NEWS_BY_ACTOR : "mentioned in"
    NEWS ||--o{ NEWS_BY_ACTOR : "mentions"

    ACTOR {
        text idActor PK
        text name
        text birthDate
        text deathDate
        text wikidataId
        text sitelinks
        text tmdbId
    }
    NEWS {
        text id PK "SHA-256 of link"
        text link
        text title
        text summary
        text source
        text publishedAt
    }
    NEWS_BY_ACTOR {
        text idActor PK
        text publishedAt
        text newsId
    }
```

### 6.3 Physical tables and the queries they serve

| Table | Partition key | Clustering | Query it answers |
|---|---|---|---|
| `actors` | `idActor` | — | Actor profile by ID; a record writes only the fields it carries, so a missing optional field never erases a stored value |
| `actors_by_birthday` | `monthDay` | `sitelinks DESC`, `idActor` | Actors born on a given day, most notable first; the consumer deletes a stale row when sitelinks or the birth date change ([ADR-0035](adr/0035-qlever-for-the-actor-index.md)) |
| `news` | `id` | — | Article by ID (matched articles only) |
| `news_by_actor` | `idActor` | `publishedAt DESC`, `newsId` | Latest news for an actor ([ADR-0036](adr/0036-feedpoller-and-newsmatcher.md)); each row's `role` is `subject` or `mentioned` ([ADR-0039](adr/0039-free-rule-based-role-classifier.md)) |

Almost every column is `text`, including dates and counts: a deliberate
"store what the source gave us" choice that keeps ingestion immune to upstream format
drift and pushes parsing to read time
([ADR-0008](adr/0008-cassandra-query-first-data-model.md)). The one exception is
`actors_by_birthday.sitelinks`, an `int` so it sorts numerically. Dates are ISO-8601 text,
which sorts chronologically.

The "born today" view is two single-partition reads: `actors_by_birthday` for today's
`MM-DD`, then `news_by_actor` for each of those actors. `newsTable` (imdb8 news with
word-frequency tags), `movies`, `topRatedMovies` and `actorMovies` (fed only by the imdb8 CSV
seed tier) are no longer created or written; on an existing install their data is left in
place ([ADR-0037](adr/0037-remove-imdb8-and-csv-seed-tier.md)).

---

## 7. Delivery semantics and correctness

### 7.1 What each hop guarantees

| Hop | Mechanism | Guarantee |
|---|---|---|
| Source → producer | `IndexSync`: one query, whole response rejected if incomplete. `FeedPoller`: conditional GET per feed, a failing feed skipped for the round | Best-effort per run; a failed index sync leaves the previous index, a missed poll is caught up on the next (feeds show their latest items) |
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
| **Poison**: malformed JSON, a missing required field | any other exception | Retrying can never succeed, so the record is published to **`DeadLetterTopic`** (original record verbatim, origin, exception), logged at `ERROR`, and only then **committed past**. If the dead-letter publish fails, the record is handled as transient instead ([ADR-0044](adr/0044-dead-letter-topic.md)). |

So a Cassandra outage now costs latency, not data: the consumer keeps polling, which
keeps it in its group and lets it respond to shutdown, but it retries the same record
until Cassandra returns. A permanent Cassandra-side error, such as a table that doesn't
exist, also counts as transient. It is retried at the 30 s cap and logged at `WARN` every
time, until someone fixes it (for example by running `SchemaInitializer`). That's
deliberate: waiting is the right response to a fixable schema problem, and skipping would
lose the data.

Poison records no longer break the guarantee: each one is kept in `DeadLetterTopic` for
30 days with its payload and error, and `DeadLetterReplayer` sends it back once the cause
is fixed ([ADR-0044](adr/0044-dead-letter-topic.md), implementing ADR-0020 with changes).
Every record is now processed, retried, or kept, and a dead letter raises the
`DeadLetterRecorded` alert ([ADR-0045](adr/0045-metrics-and-alerting.md)).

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
partition; everything else goes to `DeadLetterTopic` and is skipped, so one malformed
record can't wedge the stream and isn't lost either. The loop is unit-tested against
Kafka's `MockConsumer`, with no broker needed: retry, blocked commits, dead-lettering
(including a failed dead-letter publish), backoff, per-partition isolation and shutdown
([ADR-0044](adr/0044-dead-letter-topic.md)).

---

## 8. Failure modes

| Failure | Current behaviour | Detection | Gap |
|---|---|---|---|
| QLever down or erroring | `IndexSync` throws on the non-200 and exits 1; nothing is published | `log.error`, exit code | The existing index stays as it was; no fallback endpoint ([ADR-0035](adr/0035-qlever-for-the-actor-index.md)) |
| Index response truncated / inconsistent | `ActorIndexParser` rejects the whole response (not JSON, or row count ≠ declared total) | `log.error`, exit code | None: a partial index is never published |
| A feed answers 4xx/5xx or bad XML | That feed is skipped for this round; the others carry on | `log.warn` per feed per round | A feed that stays broken needs someone to update `news.feeds` |
| Feed not modified | 304; nothing parsed or published | `log.debug` | None |
| Kafka broker down at startup | `KafkaProducer` construction succeeds; `send()` callbacks fail | `log.error` per record | Records lost after `retries=3` |
| Kafka down mid-run | Producer buffers, then blocks on `max.block.ms`, then throws | — | No circuit breaker |
| Cassandra down | `DriverException` → partition rewound and paused, retried with 1–30 s backoff; nothing commits past the failure | `log.warn` per retry | None for data; latency grows until Cassandra returns ([§7.2](#72-where-the-guarantee-breaks-failed-records)) |
| Cassandra table/keyspace missing | Treated as transient: retried at the 30 s cap until the schema exists | `log.warn` every retry | That partition stalls until someone runs `SchemaInitializer`; no data lost |
| Malformed JSON / missing field | `fromJson()` throws → published to `DeadLetterTopic` with its origin and error, then committed past | `log.error` with partition and offset; the envelope in `DeadLetterTopic` | None: kept 30 days, replayable with `DeadLetterReplayer` ([ADR-0044](adr/0044-dead-letter-topic.md)) |
| `DeadLetterTopic` unavailable | The dead-letter publish fails → the record is handled as transient (rewound, paused, retried) | `log.error` per attempt | That partition stalls until the topic is back; no data lost |
| Consumer crash / restart | Resumes from the last committed offset; uncommitted records are replayed | — | None: duplicates, absorbed by the idempotent upsert |
| Consumer group rebalance | Partitions move between instances; the new owner starts from the committed offset | — | Duplicates of in-flight records, absorbed by the upsert |
| `FeedPoller` restart | The in-memory "already published" set is empty, so each feed's current items are published once more | — | Duplicates, absorbed by the idempotent upsert |
| `NewsMatcher` starts before any index exists | Waits for the index loader to catch up with `ActorTopic`, logging every 30 s | `log.info` | With an empty `ActorTopic` it is ready at once and matches nothing until `IndexSync` runs; those articles can be re-matched by resetting the group |

---

## 9. Scaling model

### 9.1 Today

Everything is single-node: one Kafka broker, 3-partition topics (as Compose creates them),
one instance of each consumer, `SimpleStrategy` RF=1 Cassandra. Volume is small: one daily
index sync of ~80k records, and a few dozen articles per poll. Neither source is queried
per actor, so adding actors doesn't add external calls.

### 9.2 Scaling path, in dependency order

```mermaid
graph LR
    A["Increase topic<br/>partitions"] --> B["Run more consumer<br/>instances per group"]
    B --> C["Batch commits<br/>(per poll, not per record)"]
    C --> D["Cassandra: NetworkTopologyStrategy<br/>RF≥3, LOCAL_QUORUM"]
    D --> E["NewsMatcher: multi-pattern<br/>matcher if needed"]
```

1. **Partitions first.** Keying is already correct ([ADR-0004](adr/0004-topic-per-entity-keyed-by-id.md)),
   so raising the partition count is a config change that preserves per-entity ordering.
2. **Then more consumer instances.** Each consumer is a member of a consumer group, so
   starting N instances of `ActorConsumer` or `NewsMatcher` spreads the partitions across
   them automatically, up to one instance per partition. No code change is needed, because
   neither consumer keeps state between records; each `NewsMatcher` instance rebuilds its
   own copy of the name index from `ActorTopic`
   ([ADR-0026](adr/0026-replace-spark-with-plain-kafka-consumers.md)).
3. **Then batch the commits.** Each record costs a synchronous Cassandra write *and* a
   synchronous `commitSync`, a broker round trip. Committing once per poll batch, and
   executing writes asynchronously within a batch, removes most of that per-record
   latency. The change belongs in `CommitAfterWriteLoop`, and a batch commit must stop at
   the first record that hasn't succeeded, to keep §7.2's guarantee.
4. **Then replication.** RF=1 means any node loss is data loss.
5. **Producers scale with sources, not actors.** More actors is `index.minSitelinks`; more
   news is more entries in `news.feeds`. Matching costs per article grow with its length,
   not with the ~78k names ([ADR-0036](adr/0036-feedpoller-and-newsmatcher.md)); a
   multi-pattern matcher (e.g. Aho-Corasick) only becomes worth it if names grow long or
   numerous far beyond today.

### 9.3 Constraints worth naming

- **Per-record synchronous commit and write** (see step 3): fine at tens of records a day,
  and the first thing to change under real volume.
- **The name index is held in memory by every `NewsMatcher` instance** (~78k names). Fine
  at this size; it's rebuilt from `ActorTopic` on start, so start-up time grows with the
  index.
- **`IndexSync` holds the parsed index in memory before publishing** (~80k actors, ~48 MB
  of heap, measured 2026-10-04). The response itself is streamed, so memory grows with the
  number of actors only, not with the size of the JSON.
- **The Cassandra driver is the end-of-life 3.x line**
  ([ADR-0030](adr/0030-datastax-driver-4-migration.md)). It isn't a scaling blocker at
  this size, but it limits which Cassandra features and security fixes are available.

---

## 10. Cross-cutting concerns

| Concern | Current state | Decision |
|---|---|---|
| Configuration | `config.properties` on the classpath per module, fail-fast static loader, defaults in code; any key can be overridden by an environment variable (`kafka.broker` → `KAFKA_BROKER`) | [ADR-0013](adr/0013-env-vars-for-secrets.md), [ADR-0034](adr/0034-docker-compose-kraft-java21.md) |
| Secrets | None: every source is public (Wikidata via QLever, RSS feeds). The imdb8 API keys are gone with the provider ([ADR-0037](adr/0037-remove-imdb8-and-csv-seed-tier.md)); environment variables remain the rule for any future secret | [ADR-0013](adr/0013-env-vars-for-secrets.md) |
| Logging | SLF4J 2 with Logback in both modules, configured by each module's `logback.xml` | — |
| Serialization | JSON strings via `org.json` (codec in `imdb-common`), `String` (de)serializers | [ADR-0005](adr/0005-json-wire-format.md) |
| Lifecycle | JVM shutdown hook in each process. Producer: `shutdown()` → `flush()` + `close()` in `finally`. Consumers: `shutdown()` → `consumer.wakeup()` → `close()` in `finally` | — |
| Metrics | Micrometer: `:9404/metrics` in each pipeline service (`MetricsServer`), Actuator `/prometheus` on the read API's unpublished port 8081. Prometheus, Alertmanager and Grafana in the Compose profile `monitoring`; 9 alert rules, unit-tested with `promtool` | [ADR-0045](adr/0045-metrics-and-alerting.md) |
| Tracing | None | [ADR-0023](adr/0023-observability-stack.md) |
| Tests | JUnit 4 (60 tests): wire formats (`imdb-common`), index query and parser, feed fetch/parse (local HTTP server) (`kafka-producer`), name matching, index loading and the commit/retry loop against `MockConsumer` (`stream-processor`); no integration tests | — |
| Build | Maven multi-module (parent POM + `imdb-common`), Java 21, one `mvn clean install` at the root | [ADR-0024](adr/0024-parent-pom-and-shared-module.md), [ADR-0031](adr/0031-shared-module-owns-wire-codec.md) |
| Packaging | `mvn package` + `exec:java` on the host; or two Java 21 images from one multi-stage `Dockerfile` (module jar + dependencies on the classpath, no fat jar), run by `docker-compose.yml`, not yet run end-to-end | [ADR-0034](adr/0034-docker-compose-kraft-java21.md) |

---

## 11. Quality attributes

| Attribute | Target | Achieved | Evidence |
|---|---|---|---|
| Ingestion latency | Near-real-time | News: up to one poll interval (15 min) from publication to `NewsTopic`, then ≤500 ms poll + one write per matched actor + one commit (estimated, not measured). Index: daily | `news.pollMinutes`; `poll(Duration.ofMillis(500))` |
| Serving latency | < 100 ms point read | Met: single-partition CQL read | Data model [§6.3](#63-physical-tables-and-the-queries-they-serve) |
| Durability | No loss once in Kafka | Met across restarts and Cassandra outages; records that can't be decoded are kept in `DeadLetterTopic` for 30 days and can be replayed | [§7.2](#72-where-the-guarantee-breaks-failed-records), [ADR-0044](adr/0044-dead-letter-topic.md) |
| Availability | Best-effort, dev-grade | Single node everywhere, RF=1 | [§9.1](#91-today) |
| Upstream cost | Independent of the number of actors | Met: one index query a day, one conditional GET per feed per poll | [ADR-0033](adr/0033-news-first-rss-ingestion.md), [ADR-0035](adr/0035-qlever-for-the-actor-index.md) |
| Operability | Failures are noticed without anyone looking | **Adequate**: metrics, tested alerts and a dashboard (optional profile); one-command startup; checked end to end in CI. No notification channel is configured by default | [ADR-0045](adr/0045-metrics-and-alerting.md), [ADR-0040](adr/0040-end-to-end-checks-in-github-actions.md) |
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
  [ADR-0012](adr/0012-csv-local-cache-tier.md). (The whole CSV tier was later removed: [ADR-0037](adr/0037-remove-imdb8-and-csv-seed-tier.md).)
- ~~Failed records are skipped, not retried~~ — **fixed**. A failed record used to be
  left uncommitted while the next success in its partition committed past it, so
  Cassandra outages lost data. `CommitAfterWriteLoop` now rewinds, pauses and retries on
  Cassandra errors, and skips only records that can't be decoded.
  → [§7.2](#72-where-the-guarantee-breaks-failed-records)
- ~~No "news by actor" query path~~ — **fixed**. `NewsMatcher` writes `news_by_actor`
  (`((idActor), publishedAt DESC, newsId)`), so an actor's latest articles are one
  partition read. → [ADR-0036](adr/0036-feedpoller-and-newsmatcher.md)
- ~~Per-actor API calls, quota, key rotation, rate-limit heuristic~~ — **gone from the live
  pipeline**. The index is one Wikidata query a day and news comes from public feeds; the
  imdb8 client and its seed tier are removed entirely ([ADR-0037](adr/0037-remove-imdb8-and-csv-seed-tier.md)).
  → [ADR-0033](adr/0033-news-first-rss-ingestion.md), [ADR-0035](adr/0035-qlever-for-the-actor-index.md)

**Remaining**, ordered by impact:

1. **End-to-end runs only in CI.** The `End-to-end` GitHub Actions workflow starts the
   whole Compose stack and checks the index, birthdays, matched news and roles in
   Cassandra, on code PRs and weekly
   ([ADR-0040](adr/0040-end-to-end-checks-in-github-actions.md)). It depends on live
   QLever and feeds, and there's still no long-running deployment.
2. **Matching is name-based.** Mentions are labelled (`subject` / `mentioned`), and a
   namesake is dropped when a better-known actor has the same name
   ([ADR-0039](adr/0039-free-rule-based-role-classifier.md): 81% precision on "about this
   actor", vs 60% before). Still missed: subjects named only in the summary, namesakes
   whose counterpart isn't indexed, other spellings and single-word names.
   → [ADR-0036](adr/0036-feedpoller-and-newsmatcher.md), [comparison](news-role-comparison.md)
3. **The index favours "notable people who acted"** (politicians outrank actors by
   sitelinks) and depends on QLever with no fallback. It's refreshed daily as a delta, and
   actors who leave it are removed ([ADR-0041](adr/0041-daily-index-refresh-in-the-producer.md),
   [ADR-0042](adr/0042-delta-index-sync.md)).
   → [ADR-0035](adr/0035-qlever-for-the-actor-index.md)
4. **The Cassandra driver is still the EOL 3.x line.** `cassandra-driver-core:3.11.5`
   was deliberately not bumped alongside ADR-0029 — the current DataStax driver 4.x is
   a full API rewrite, not a version bump. → [ADR-0030](adr/0030-datastax-driver-4-migration.md)
5. **Alerts notify nobody until a channel is set up.** Dead letters, failing writes, lag,
   a failed index refresh and silent feeds all raise alerts
   ([ADR-0045](adr/0045-metrics-and-alerting.md)), but only with the `monitoring` profile
   running, and Alertmanager has no receiver configured by default. Kafka and Cassandra
   themselves aren't measured. → [§7.2](#72-where-the-guarantee-breaks-failed-records)
6. **No movie data.** Movie metadata, the top-250 ranking and filmographies came only from
   the imdb8 CSV seed tier, now removed. A new source would be its own decision. → [ADR-0037](adr/0037-remove-imdb8-and-csv-seed-tier.md)
7. **`SimpleStrategy` RF=1** — no replication, single point of data loss.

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

**Status (2026-09-30, later):** 0033 is built as [0036](adr/0036-feedpoller-and-newsmatcher.md):
`FeedPoller` replaces `NewsProducer`, and `NewsMatcher` replaces `NewsConsumer`. The index
query now falls back to Wikidata's `mul` label (79.7k actors). Sections 1–12 above
describe this system. What's left: an end-to-end run, and removing the legacy imdb8 code
and seed CSVs.

**Status (2026-09-30, latest):** the imdb8 provider, `DataSeedRunner`, the CSV seed tier and
the `News` model are removed ([0037](adr/0037-remove-imdb8-and-csv-seed-tier.md)). The
pipeline has no API key or unofficial provider left. What remains is an end-to-end run and
scheduling `IndexSync`.
