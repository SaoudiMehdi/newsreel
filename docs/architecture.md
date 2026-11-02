# Newsreel architecture

> Describes the system on `develop` (2026-10-09). Decisions link to the ADR that records
> them; [`adr/README.md`](adr/README.md) is the index.

## Contents

- [1. Why this architecture exists](#1-why-this-architecture-exists)
- [2. System context](#2-system-context)
- [3. Containers](#3-containers)
- [4. Components](#4-components)
- [5. Runtime views](#5-runtime-views)
- [6. Data architecture](#6-data-architecture)
- [7. Delivery semantics and correctness](#7-delivery-semantics-and-correctness)
- [8. Failure modes](#8-failure-modes)
- [9. Scaling model](#9-scaling-model)
- [10. Cross-cutting concerns](#10-cross-cutting-concerns)
- [11. Quality attributes](#11-quality-attributes)
- [12. Known limitations](#12-known-limitations)
- [13. How it got here](#13-how-it-got-here)

---

## 1. Why this architecture exists

### 1.1 The problem

The system answers "which notable actors were born today, and what is the news about
them?". Its data comes in two shapes:

| Data shape | Example | Change frequency | Access pattern |
|---|---|---|---|
| **Reference data** | The actor index: names, birth dates, notability | Days to months | Point lookups by id and by birthday |
| **Event data** | News articles | Minutes | Append-only, read by actor and by time |

The sources constrain the design as much as the data does:

1. **They are pull-only.** Neither Wikidata nor an RSS feed pushes changes, so "real time"
   means polling: every 15 minutes for feeds, daily for the index.
2. **They can't be queried per actor at scale.** Free per-actor news search is
   rate-limited or development-only. So both sources are pulled **in bulk**, and articles
   are linked to actors locally ([ADR-0033](adr/0033-news-first-rss-ingestion.md)).
3. **They fail quietly.** A SPARQL endpoint can answer HTTP 200 with a truncated body, and
   feeds move, block bots or disappear. Responses are therefore validated as a whole, and
   one failing feed doesn't stop the others
   ([ADR-0035](adr/0035-qlever-for-the-actor-index.md), [ADR-0036](adr/0036-feedpoller-and-newsmatcher.md)).

### 1.2 The forces

| Force | Consequence for the design |
|---|---|
| Fetching is the expensive, fragile part | Fetch once, keep the result in a durable, replayable log, fan out from there |
| Cost must not grow with the number of actors | Pull sources in bulk; match locally, against an in-memory index |
| News arrives as a stream, the index as a daily snapshot | Two ingestion paths, one log, one serving store |
| Readers want "born today" and "news for actor X", fast | One table per query: `actors_by_birthday`, `news_by_actor` |
| A downstream failure must not lose fetched data | Kafka between ingestion and processing; offsets committed only after the write |

### 1.3 Why *these* components

**Why a log (Kafka), and not HTTP straight into a database?**
Matching and storage are the parts most likely to break: a bad parse, Cassandra down, a
matcher bug. With a durable log, a processing failure costs a replay, not a re-fetch, and
articles still in `NewsTopic` can be re-matched against a grown index. The compacted
`ActorTopic` goes further: it *is* the actor index, so Cassandra can be rebuilt from it.
Producers and consumers also deploy and restart independently.
→ [ADR-0003](adr/0003-kafka-as-ingestion-buffer.md), [ADR-0032](adr/0032-wikidata-actor-index.md)

**Why plain Kafka consumers, and not a stream processor?**
The processing is per record: parse, match, upsert. The only state is a name index rebuilt
from Kafka, and there are no windows, joins or aggregations. A `KafkaConsumer` loop in a
consumer group already provides what's needed: parallelism across partitions, commits
after the write, and scale-out by adding instances. If stateful processing is ever
needed, Kafka Streams is the next step, not a cluster framework.
→ [ADR-0026](adr/0026-replace-spark-with-plain-kafka-consumers.md)

**Why Cassandra, and not PostgreSQL?**
Every read is "one partition": an actor's news, newest first, or the actors born on a day,
most notable first. Writes are idempotent upserts keyed by Wikidata id or article hash, which
is Cassandra's happy path. There is no unique-constraint contention, and replaying a
record rewrites the same row. That is what lets the pipeline rely on at-least-once
delivery instead of transactional exactly-once.
→ [ADR-0008](adr/0008-cassandra-query-first-data-model.md), [ADR-0009](adr/0009-at-least-once-with-idempotent-upserts.md)

**Why no batch layer?**
A batch layer recomputes views from an immutable master dataset. Here, the compacted
`ActorTopic` and `NewsTopic`'s retention window already are the replayable record, and the
index is re-queried daily anyway. A batch layer would be a second code path computing the
same views.
→ [ADR-0002](adr/0002-kappa-architecture.md)

### 1.4 Non-goals

- **Not an IMDb mirror.** Coverage is notable actors (Wikidata, ≥5 sitelinks) and the news
  naming them in a handful of entertainment feeds. There is no movie data.
- **Not authenticated or multi-tenant.** The read API is read-only and bound to localhost.
  Exposing it is a deployment decision.
- **Not exactly-once.** It is at-least-once plus idempotent writes, by design (§7).
- **Not semantic understanding.** An article is linked to every indexed actor whose full
  name it contains, labelled `subject` or `mentioned` by rule
  ([ADR-0039](adr/0039-free-rule-based-role-classifier.md)). An LLM step is designed but
  not built ([ADR-0038](adr/0038-llm-article-enrichment.md)).

---

## 2. System context

```mermaid
graph LR
    subgraph external["External (public, no key)"]
        WD["Wikidata<br/>via QLever SPARQL"]
        RSS["Entertainment<br/>RSS / Atom feeds"]
    end

    subgraph system["Streaming pipeline"]
        P["Ingestion"]
        K["Kafka"]
        S["Matching + storage"]
        C[("Cassandra")]
        API["Read API + page"]
        MON["Prometheus + Alertmanager"]
    end

    USER["Reader<br/>(browser)"]
    OPS["Operator<br/>(Grafana, Discord)"]

    WD -->|"HTTPS · SPARQL JSON, daily"| P
    RSS -->|"HTTPS · XML, every 15 min"| P
    P --> K --> S --> C --> API
    API -->|"HTML / JSON"| USER
    MON -->|"alerts"| OPS

    style external fill:#f5f5f5,stroke:#999
    style system fill:#eef6ff,stroke:#4a7fb5
```

| External party | Relationship | Notes |
|---|---|---|
| Wikidata, via QLever | Queried once a day | One query returns the whole index, with each actor's description and Commons image ([ADR-0060](adr/0060-actor-description-and-image.md)); QLever is a research service with no uptime guarantee ([ADR-0035](adr/0035-qlever-for-the-actor-index.md)) |
| Entertainment feeds | Polled every 15 minutes | Conditional GET; the list is configuration ([ADR-0036](adr/0036-feedpoller-and-newsmatcher.md)) |
| Wikimedia Commons | Asked by the read API for an actor's photo, when first viewed | Lookup and thumbnail cached for a day, served from Newsreel with its credit ([ADR-0065](adr/0065-actor-photos-from-commons.md)) |
| Reader | Uses the website (newsreel-web) or the JSON API | Read-only, localhost only ([ADR-0043](adr/0043-read-api-and-page.md), [ADR-0072](adr/0072-remove-the-read-api-pages.md)) |
| Operator | Watches Grafana; receives alerts in Discord | Optional `monitoring` Compose profile ([ADR-0045](adr/0045-metrics-and-alerting.md)) |

---

## 3. Containers

```mermaid
graph TB
    WD["Wikidata (QLever)"]
    RSS["RSS / Atom feeds"]

    subgraph ingest["kafka-producer"]
        IS["index-sync<br/>(one-shot at install)"]
        PA["producer<br/>FeedPoller every 15 min<br/>IndexScheduler daily"]
    end

    subgraph kafka["Kafka (KRaft, 1 broker)"]
        TA["ActorTopic (compacted)<br/>key = Wikidata id"]
        TN["NewsTopic<br/>key = SHA-256(link)"]
        TD["DeadLetterTopic<br/>30-day retention"]
    end

    subgraph proc["stream-processor"]
        ASC["actor-consumer"]
        NM["news-matcher<br/>+ in-memory name index"]
        INIT["schema-init (one-shot)"]
    end

    CASS[("Cassandra 4.1<br/>newsreel")]
    API["read-api<br/>Spring Boot 4.1"]
    BAK["cassandra-backup<br/>daily CSV export"]
    PROM["prometheus · alertmanager · grafana<br/>(profile: monitoring)"]

    WD --> IS
    WD --> PA
    RSS --> PA
    IS --> TA
    PA --> TA
    PA --> TN
    TA -->|"group newsreel-actor-consumer"| ASC
    TA -->|"replayed from the start, no group"| NM
    TN -->|"group newsreel-news-matcher"| NM
    ASC -.->|"unprocessable"| TD
    NM -.->|"unprocessable"| TD
    ASC --> CASS
    NM --> CASS
    INIT --> CASS
    CASS -->|"news tables, 03:00 UTC"| BAK
    BAK --> FILES[("./backups<br/>14 days")]
    CASS --> API
    TD --> API
    PROM -.->|"scrape :9404, :8081"| ingest
    PROM -.-> proc
    PROM -.-> API
    PROM -.-> BAK

    style ingest fill:#fff4e6,stroke:#d68910
    style kafka fill:#eaf4ea,stroke:#4a8f4a
    style proc fill:#eef6ff,stroke:#4a7fb5
```

| Container (Compose service) | Responsibility | Decisions |
|---|---|---|
| `index-sync` | One-shot at install: query QLever, publish the first actor index to `ActorTopic` | [ADR-0032](adr/0032-wikidata-actor-index.md), [ADR-0035](adr/0035-qlever-for-the-actor-index.md) |
| `producer` | Poll the feeds every 15 minutes and publish new articles to `NewsTopic`; re-run the index sync daily at 04:00 UTC, as a delta, with retries | [ADR-0036](adr/0036-feedpoller-and-newsmatcher.md), [ADR-0041](adr/0041-daily-index-refresh-in-the-producer.md), [ADR-0042](adr/0042-delta-index-sync.md) |
| `kafka`, `kafka-init` | Durable, replayable log; `kafka-init` creates the three topics with 3 partitions each (`DeadLetterTopic`: 1) | [ADR-0004](adr/0004-topic-per-entity-keyed-by-id.md), [ADR-0034](adr/0034-docker-compose-kraft-java21.md) |
| `actor-consumer` | `ActorTopic` → `actors`, `actors_by_birthday` | [ADR-0026](adr/0026-replace-spark-with-plain-kafka-consumers.md) |
| `news-matcher` | `NewsTopic` → match against the index → `news`, `news_by_actor`, `news_by_day` | [ADR-0036](adr/0036-feedpoller-and-newsmatcher.md), [ADR-0039](adr/0039-free-rule-based-role-classifier.md) |
| `schema-init` | One-shot: keyspace and tables, adding missing columns; idempotent | [ADR-0008](adr/0008-cassandra-query-first-data-model.md) |
| `cassandra` | Serving store | [ADR-0008](adr/0008-cassandra-query-first-data-model.md) |
| `read-api` | The JSON API over Cassandra on port 8080 (the website is newsreel-web, [ADR-0072](adr/0072-remove-the-read-api-pages.md)); the dead letters over `DeadLetterTopic` on the operator port, 8082 ([ADR-0059](adr/0059-operator-port-for-dead-letters.md)) | [ADR-0043](adr/0043-read-api-and-page.md), [ADR-0044](adr/0044-dead-letter-topic.md) |
| `cassandra-backup` | Daily CSV export of the news tables to `./backups`, kept 14 days; serves backup metrics and is alerted on | [ADR-0049](adr/0049-daily-news-backup.md), [ADR-0053](adr/0053-backup-metrics-and-alerts.md) |
| `prometheus`, `alertmanager`, `grafana` | Metrics, alert rules and notifications, dashboard; only with `--profile monitoring` | [ADR-0045](adr/0045-metrics-and-alerting.md) |

The pipeline modules share a parent POM, which manages every version, and the
`newsreel-common` module, which owns the Kafka wire contract. Producers serialise with the
same code consumers parse with
([ADR-0024](adr/0024-parent-pom-and-shared-module.md), [ADR-0031](adr/0031-shared-module-owns-wire-codec.md)).
The read API inherits from Spring Boot's parent instead, so Spring manages its versions.

---

## 4. Components

### 4.1 kafka-producer

```
IndexSync (index-sync; and daily through IndexScheduler)   ProducerApplication
  ├─ WikidataActorQuery   SPARQL (en, then mul label)        ├─ FeedPoller (own thread), every news.pollMinutes
  ├─ SparqlClient ──HTTPS──▶ QLever                          │    ├─ FeedFetcher   conditional GET per feed
  ├─ ActorIndexParser     streamed; rejects truncated or     │    ├─ FeedParser    RSS 2.0 / Atom → Article
  │                       inconsistent responses whole      │    ├─ SeenArticles  skips already-published ids
  ├─ ActorTopicSnapshot   fingerprints of ActorTopic         │    └─ KafkaProducers ──▶ NewsTopic
  ├─ IndexDelta           changed + tombstones, 5% guard     └─ IndexScheduler (own thread): IndexSync at
  └─ KafkaProducers ──▶ ActorTopic                                index.syncTimeUtc, 3 retries 60 min apart
```

| Component | Role |
|---|---|
| `IndexSync`, `index/` | Build the index from one SPARQL query, compare it with `ActorTopic`, and publish only the difference ([ADR-0042](adr/0042-delta-index-sync.md)). Parsing is streamed: ~48 MB of heap for ~80k actors, measured before ADR-0046 added ~3k. `--full` republishes everything; `--dry-run` skips Kafka |
| `FeedPoller`, `feed/` | Fetch with ETag / Last-Modified. Parse RSS and Atom with DOCTYPEs refused (XXE-safe), strip HTML, keep only title, summary (≤1,000 characters) and link. Remember the last 20,000 published ids. `--once --dry-run` skips Kafka |
| `IndexScheduler` | Run `IndexSync` daily inside the producer, with retries; the current index stays in use until a run succeeds ([ADR-0041](adr/0041-daily-index-refresh-in-the-producer.md)) |
| `KafkaProducers` | The one producer configuration: `acks=all`, idempotent, `retries=3` |

### 4.2 stream-processor

```
ActorConsumer / NewsMatcher   (main + shutdown hook → consumer.wakeup())
    ├─ KafkaConsumer(group.id, auto-commit off, auto.offset.reset=earliest)
    ├─ [NewsMatcher] ActorIndexLoader: replay ActorTopic → NameIndex; wait for ≥ matcher.minIndexNames
    └─ CommitAfterWriteLoop: poll(500 ms), then per record:
         decode (newsreel-common) → handler writes to Cassandra → commitSync(offset + 1)
         DriverException  → rewind + pause partition, retry with backoff          (§7.2)
         anything else    → DeadLetterTopic, then commit past it
```

| Component | Role |
|---|---|
| `ActorConsumer` | Upsert `actors`, writing only the fields a record carries; keep `actors_by_birthday` in step, deleting the stale row when the birth date or sitelinks change; a tombstone deletes both rows ([ADR-0042](adr/0042-delta-index-sync.md)) |
| `NewsMatcher` | Match title and summary; store matched articles in `news`, one `news_by_actor` row per actor, and one `news_by_day` row for the cross-actor feed ([ADR-0051](adr/0051-latest-news-feed-and-trending.md)). Unmatched articles stay in Kafka only |
| `NameIndex`, `Tokens` | Every run of 2–6 consecutive tokens is looked up, so cost grows with the article, not with the ~83k names. Case-sensitive, whole-word; single-word names skipped |
| `RoleClassifier` | `subject` if named in the title, otherwise `mentioned`; of matched actors sharing a name, keep the one with most sitelinks ([ADR-0039](adr/0039-free-rule-based-role-classifier.md)) |
| `ActorIndexLoader` | Replay the compacted `ActorTopic` into `NameIndex` without a consumer group, signal ready when caught up, then apply updates and tombstones |
| `CommitAfterWriteLoop` | The shared poll → handle → commit loop: retry transient failures, dead-letter the rest (§7.2) |
| `KafkaDeadLetters`, `DeadLetterEnvelope` | Publish an unprocessable record with its origin and error; acknowledged before the loop commits past it ([ADR-0044](adr/0044-dead-letter-topic.md)) |
| `DeadLetterReplayer` | On demand: re-publish dead letters to their original topic (`--topic`, `--since`, `--dry-run`) |
| `CassandraConnector` | One `CqlSession` per process: Cassandra Java driver 4.x, the same line as the read API, with the local datacenter and a 12 s request timeout from config ([ADR-0048](adr/0048-cassandra-driver-4.md)) |
| `SchemaInitializer`, `cassandra/` | Keyspace (`SimpleStrategy`, RF=1) and tables, `IF NOT EXISTS`, adding missing columns (read from `system_schema`) |

### 4.3 newsreel-common

| Component | Role |
|---|---|
| `Actor`, `Article` | Wire models with their own JSON codec: producers write `toJson()`, consumers read `fromJson()` ([ADR-0005](adr/0005-json-wire-format.md)) |
| `ActorFields`, `ArticleFields`, `Topics` | Field-name constants and topic names. Golden tests pin the literal names, because renaming one would break the records already in the topics ([ADR-0031](adr/0031-shared-module-owns-wire-codec.md)) |
| `AppConfig` | Loads the running module's `config.properties`; any key can be overridden by an environment variable (`kafka.broker` → `KAFKA_BROKER`) |
| `MetricsServer` | Micrometer Prometheus registry with JVM metrics and an `app` tag, served at `:9404/metrics` ([ADR-0045](adr/0045-metrics-and-alerting.md)) |

Keep this module small: a change here rebuilds every deployable.

### 4.4 read-api

Layered, with dependencies pointing inwards ([ADR-0043](adr/0043-read-api-and-page.md)):

| Layer | Contents |
|---|---|
| `domain/` | Plain Java, no Spring or Cassandra: models (with the age rule), the `ActorReadStore` and `DeadLetterReader` ports, and the services, including `ActorSearchService`, the in-memory name index ([ADR-0050](adr/0050-actor-search-and-ui-release-1.md)), and `NewsFeedService`, the cross-actor feed and trending ([ADR-0051](adr/0051-latest-news-feed-and-trending.md), scored as in [ADR-0055](adr/0055-trending-favours-recent-and-unusual-news.md)), and `OnThisDayService`, who died on a day, read from the same name index ([ADR-0052](adr/0052-on-this-day-from-the-search-index.md)) |
| `infrastructure/` | `CassandraActorReadStore` (explicit CQL, driver 4.x; `text` columns typed once, unparseable → `null`), `KafkaDeadLetterReader` (newest records, no consumer group), `SearchIndexRefresher` (rebuilds the search index every 15 minutes), Spring wiring |
| `web/` | Controllers, response DTOs, JSON errors (`400`/`404`/`405`), security headers |
| `static/` | The operator's dead-letters page: plain HTML, CSS and JavaScript, no build step, no inline code (strict CSP). No public page: the website is newsreel-web ([ADR-0072](adr/0072-remove-the-read-api-pages.md)) |

It runs on virtual threads, on three ports: the public one (8080: the API and
`/health`), the operator one (8082: the dead letters, which answer 404 on 8080 however the
path is spelled; [ADR-0059](adr/0059-operator-port-for-dead-letters.md)), and the unpublished
management one (8081: `/prometheus`).

**Search** is the one query Cassandra can't answer: "name starts with" has no partition
key. The read API therefore keeps every name in memory (~83k actors, a few MB), rebuilt
from a full scan of `actors` every 15 minutes, and answers prefix queries by binary search.
That's eventually consistent, and each instance holds its own copy; a shared search service
would only pay off at many instances or millions of names
([ADR-0050](adr/0050-actor-search-and-ui-release-1.md)).
When nothing matches, search retries allowing a typo or two per word, by scanning the
distinct words, most of them ruled out first by a cheap letter-count bound (a few ms;
[ADR-0054](adr/0054-typo-tolerant-search.md), [ADR-0058](adr/0058-fuzz-every-word-with-a-letter-bound.md)).
The same index answers "who died on this day": it already holds every death date, so that
page needs no table of its own ([ADR-0052](adr/0052-on-this-day-from-the-search-index.md)).

---

## 5. Runtime views

### 5.1 Actor index sync (daily)

```mermaid
sequenceDiagram
    participant IS as IndexSync
    participant Q as QLever (Wikidata)
    participant K as Kafka
    participant AC as ActorConsumer
    participant CASS as Cassandra

    IS->>Q: one SPARQL query (actors with a day-precision birth date and ≥5 sitelinks)
    Q-->>IS: ~83k rows + declared total
    Note over IS: reject the whole response if incomplete or row count ≠ declared total
    IS->>K: replay ActorTopic: fingerprint per actor id
    Note over IS: delta = new or changed actors + ids that left (withheld if > 5% at once)
    IS->>K: produce changed actors and tombstones (key = Wikidata id)
    loop poll(500 ms)
        AC->>K: poll ActorTopic
        AC->>CASS: read previous birthDate / sitelinks
        alt tombstone
            AC->>CASS: delete actors_by_birthday row, then actors row
        else actor
            AC->>CASS: replace actors_by_birthday row if its key changed
            AC->>CASS: upsert actors (last)
        end
        AC->>K: commitSync(offset + 1)
    end
```

The first run on an empty topic publishes everything. After that, a run typically
publishes a few hundred records. Compaction keeps the latest record per key and drops
tombstoned ones.

### 5.2 News ingestion and matching (continuous)

```mermaid
sequenceDiagram
    participant FP as FeedPoller
    participant F as RSS / Atom feeds
    participant K as Kafka
    participant NM as NewsMatcher
    participant CASS as Cassandra

    loop every 15 min, each feed
        FP->>F: GET (If-None-Match / If-Modified-Since)
        F-->>FP: 304, or the feed
        FP->>K: produce each new article to NewsTopic, key = SHA-256(link)
    end

    Note over NM: at startup: replay ActorTopic into NameIndex, wait for ≥ 10,000 names
    loop poll(500 ms)
        NM->>K: poll NewsTopic
        Note over NM: match(title) ∪ match(summary), label subject / mentioned
        alt at least one actor
            NM->>CASS: read news.publishedAt if stored, then insert news, news_by_actor (one row per actor), news_by_day
        end
        NM->>K: commitSync(offset + 1)
    end
```

### 5.3 Install

Compose orders the one-shot jobs:
1. `kafka-init` creates the topics, and `schema-init` creates the tables.
2. `index-sync` publishes the first index.
3. `news-matcher` starts only after `index-sync` succeeds, so its first articles aren't
   matched against an empty index.

---

## 6. Data architecture

### 6.1 Tiers

| Tier | Store | Retention | Purpose |
|---|---|---|---|
| Sources | Wikidata (via QLever), RSS feeds | External | Actor index, news |
| Event log | `ActorTopic` (compacted), `NewsTopic`, `DeadLetterTopic` | Compacted / broker default / 30 days | The index itself; the replay window for re-matching; failed records |
| Serving | Cassandra `newsreel` | Unlimited, RF=1 | Single-partition reads |
| Backup | `./backups/newsreel-<time>.tar.gz`: CSV of `news`, `news_by_actor` and `news_by_day` | Daily, 14 days, on the same host until copied off | The one dataset that can't be fetched again ([ADR-0049](adr/0049-daily-news-backup.md)) |

### 6.2 Tables and the queries they serve

| Table | Partition key | Clustering | Query |
|---|---|---|---|
| `actors` | `idActor` | — | An actor by id. A record writes only the fields it carries, so a missing optional field never erases a stored value. Includes Wikidata's English description and the Commons image file ([ADR-0060](adr/0060-actor-description-and-image.md)) |
| `actors_by_birthday` | `monthDay` (`MM-DD`) | `sitelinks DESC`, `idActor` | Actors born on a day, most notable first, with their description and image |
| `news` | `id` (SHA-256 of the link) | — | An article; matched articles only |
| `news_by_actor` | `idActor` | `publishedAt DESC`, `newsId` | An actor's latest news, each row with its `role` (`subject` / `mentioned`) |
| `news_by_day` | `day` (UTC, `YYYY-MM-DD`) | `publishedAt DESC`, `newsId` | The latest news across all actors, and trending; `actors` lists the ids and roles of the actors named ([ADR-0051](adr/0051-latest-news-feed-and-trending.md)); `summary` is a standfirst of at most 240 characters, as in `news_by_actor` ([ADR-0061](adr/0061-standfirst-in-news-lists.md)) |

**"Born today"** is one read of `actors_by_birthday`, plus one `news_by_actor` read per
actor shown.

**Column types.** Almost every column is `text`, including dates (ISO-8601, which sorts
chronologically) and counts. This keeps ingestion immune to upstream format drift. The
read API types values once, and an unparseable value becomes `null`, not an error. The
exception is `actors_by_birthday.sitelinks`, an `int` so it sorts numerically
([ADR-0008](adr/0008-cassandra-query-first-data-model.md)).

Earlier releases created tables that are no longer written (`newsTable`, `movies`,
`topRatedMovies`, `actorMovies`). They are left in place on existing installs
([ADR-0037](adr/0037-remove-imdb8-and-csv-seed-tier.md)).

---

## 7. Delivery semantics and correctness

### 7.1 What each hop guarantees

| Hop | Mechanism | Guarantee |
|---|---|---|
| Source → producer | `IndexSync`: one query, rejected whole if incomplete. `FeedPoller`: a failing feed is skipped for the round | Best effort per run. A failed sync keeps the previous index; a missed poll is caught up next time, since feeds show their latest items |
| Producer → Kafka | `acks=all`, idempotent, `retries=3` | No duplicates from retries. A send that still fails is logged and lost; the next run republishes it |
| Kafka → consumer | `CommitAfterWriteLoop`: auto-commit off, `commitSync(offset + 1)` after each successful write | At-least-once, across restarts, rebalances and Cassandra outages |
| Consumer → Cassandra | Prepared `INSERT` on the primary key | Idempotent upsert: replays converge |

**End to end: at-least-once, made safe by idempotent writes.** Every write is an upsert
keyed by an immutable id (Wikidata id, or the hash of the article link), so processing a
record twice yields the same rows. This is the load-bearing property of the design, and
it is why exactly-once machinery is unnecessary
([ADR-0009](adr/0009-at-least-once-with-idempotent-upserts.md)).

One key column isn't an id: `publishedAt` orders `news_by_actor` and `news_by_day`. An undated
feed item is stamped with its fetch time, and an Atom entry can change its `<updated>`, so a
copy re-published after a producer restart could carry a new time and add rows. NewsMatcher
therefore reuses the time already stored in `news` for that article id, and writes `news`
first so the time is fixed before any row depends on it. Pages of news continue after the
last row's `(publishedAt, newsId)`, so articles that share a second are neither skipped nor
repeated ([ADR-0056](adr/0056-stable-article-time-and-tie-safe-paging.md)).

<!-- Old anchor kept on purpose: ADRs 0006, 0009, 0018 and 0022 link to it, and ADR files are never edited. -->
<a id="72-where-the-guarantee-breaks-restart"></a>

### 7.2 Failed records

**Restarts are safe.** A consumer resumes from its last committed offset and replays
anything after it; a new group starts from the earliest retained offset. Replays produce
duplicates, not gaps, and the upsert absorbs them.

**Nothing commits past a failure.** Kafka offsets are per partition, so committing a later
record implicitly acknowledges every earlier one. `CommitAfterWriteLoop` therefore splits
failures in two:

| Failure | Classified by | What happens |
|---|---|---|
| **Transient**: Cassandra unreachable, a timeout, a missing table | The handler throws a Cassandra `DriverException` | The partition is **rewound** to the failed record and **paused**. It resumes after an exponential backoff (1 s, doubling, capped at 30 s) and retries the same record. Other partitions keep flowing |
| **Poison**: malformed JSON, a missing required field | Any other exception | Retrying can never succeed. The record is published to **`DeadLetterTopic`**, verbatim, with its origin and the exception, and only then committed past. If that publish fails, the record is treated as transient ([ADR-0044](adr/0044-dead-letter-topic.md)) |

So a Cassandra outage costs latency, not data. A permanent Cassandra error, such as a
missing table, is also retried, at the 30 s cap, until someone fixes it: waiting is the
right response to a fixable schema problem, and skipping would lose data.

Every record is therefore processed, retried, or kept for 30 days. A dead letter raises
the `DeadLetterRecorded` alert and can be replayed with `DeadLetterReplayer` once the
cause is fixed.

### 7.3 Ordering

Records are keyed by entity id, so all records for one actor or article land on one
partition, in order. Order across entities isn't guaranteed and isn't needed: the writes
for different keys are independent ([ADR-0004](adr/0004-topic-per-entity-keyed-by-id.md)).

### 7.4 Where error handling lives

All per-record error handling is in `CommitAfterWriteLoop`. Each consumer supplies only a
handler (decode and write) and a rule for what counts as transient
(`e instanceof DriverException`). The loop is unit-tested against Kafka's `MockConsumer`,
with no broker. The tests cover retry, blocked commits, dead-lettering (including a failed
dead-letter publish), backoff, per-partition isolation and shutdown.

---

## 8. Failure modes

Alerts are those of [`monitoring/prometheus/alerts.yml`](../monitoring/prometheus/alerts.yml)
([ADR-0045](adr/0045-metrics-and-alerting.md)).

| Failure | Behaviour | Detection | Residual risk |
|---|---|---|---|
| QLever down or erroring | The daily run fails and is retried 3 times, an hour apart; the current index stays in use | `IndexRefreshGaveUp`, then `IndexRefreshStale` after 30 h | No fallback endpoint |
| Index response truncated or inconsistent | Rejected whole; nothing published | As above | None: a partial index is never published |
| A refresh would remove > 5% of the index | Changes are published, removals withheld | Producer log | A real mass removal needs `IndexSync --full` |
| A feed failing, oversized (over 5 MB) or stalled | That feed is skipped for the round; the others carry on. The whole response must arrive within 30 s | `FeedFailing` (4 failures in 2 h) | A feed that moved needs `news.feeds` updated |
| Every feed failing | No news | `FeedsSilent` (1 h) | — |
| Cassandra down | Partition rewound and paused, retried with backoff | `CassandraWritesFailing` (10 min) | None for data; latency grows until it returns |
| Table or keyspace missing | Treated as transient, retried | `CassandraWritesFailing` | That partition waits for `schema-init` |
| Malformed record | Sent to `DeadLetterTopic`, then committed past | `DeadLetterRecorded`; the dead letters page | None: kept 30 days, replayable |
| `DeadLetterTopic` unavailable | Treated as transient | `CassandraWritesFailing` (it counts transient failures) | That partition waits |
| A consumer falling behind | Lag grows | `ConsumerLagHigh` (> 1,000 records for 30 min) | — |
| A service down | Compose restarts it (`unless-stopped`) | `ServiceDown` (5 min); `unhealthy` in `docker compose ps` | — |
| A service leaking memory | Killed at its `mem_limit` and restarted; the others are unaffected | `ServiceDown` if it keeps failing | — |
| A news backup failing | Nothing is archived (never a partial archive); retried at the next daily run, or by hand | `BackupFailed` at once; `BackupStale` after 26 h without a good one ([ADR-0053](adr/0053-backup-metrics-and-alerts.md)) | The news since the last good backup, until it succeeds |
| Cassandra's disk lost | Actors rebuilt with `IndexSync --full`; news restored from the last daily backup ([ADR-0049](adr/0049-daily-news-backup.md)) | — | Up to a day of news, mostly replayable from `NewsTopic`; all of it if the backups weren't copied off the host |
| Kafka down | Producer sends fail after retries; consumers wait | `ServiceDown` on dependants, lag | Articles from a missed poll reappear in the next one while still in the feed |
| Consumer restart or rebalance | Resumes from the committed offset | — | Duplicates, absorbed by the upsert |
| `FeedPoller` restart | Its in-memory "already published" set is empty, so current feed items are published again | — | Duplicates, absorbed by the upsert: an article keeps its first stored time ([ADR-0056](adr/0056-stable-article-time-and-tie-safe-paging.md)) |
| Read API errors | 5xx responses | `ReadApiErrors` (> 5% for 10 min) | — |

---

## 9. Scaling model

### 9.1 Today

Everything runs on a single node:
- one Kafka broker, with 3-partition topics;
- one instance of each consumer;
- Cassandra with `SimpleStrategy` RF=1.

Volume is small: one daily delta of a few hundred actors, and a few dozen articles per
poll. Neither source is queried per actor, so adding actors adds no external calls.

### 9.2 Scaling path, in dependency order

```mermaid
graph LR
    A["More partitions"] --> B["More consumer instances"]
    B --> C["Batch commits per poll"]
    C --> D["Cassandra RF≥3,<br/>NetworkTopologyStrategy"]
    D --> E["Multi-pattern matcher<br/>if needed"]
```

1. **Partitions.** Keying is already per entity, so adding partitions keeps per-entity
   ordering ([ADR-0004](adr/0004-topic-per-entity-keyed-by-id.md)).
2. **Consumer instances.** Starting N instances of a consumer spreads the partitions
   across them, up to one per partition, with no code change. Each `NewsMatcher` instance
   rebuilds its own name index from `ActorTopic`.
3. **Batch commits.** Today each record costs a synchronous write and a synchronous
   commit. Committing once per poll batch, with asynchronous writes inside the batch,
   removes most of that latency. The batch commit must stop at the first record that
   didn't succeed, to keep §7.2's guarantee.
4. **Replication.** With RF=1, losing a node loses data.
5. **Sources scale independently of actors.** More actors means lowering
   `index.minSitelinks`; more news means adding feeds. Matching cost grows with article
   length, not index size. A multi-pattern matcher (e.g. Aho-Corasick) only pays off far
   beyond today's index.

### 9.3 Constraints worth naming

- **Synchronous write and commit per record.** Fine at today's volume, and the first thing
  to change under load (step 3).
- **Each `NewsMatcher` holds the name index in memory** (~83k names). It is rebuilt on
  start, so start-up time grows with the index.
- **`IndexSync` holds the parsed index in memory** before diffing (~48 MB for ~80k actors, measured before ADR-0046 added ~3k).
  The response itself is streamed.

---

## 10. Cross-cutting concerns

| Concern | Approach | Decision |
|---|---|---|
| Configuration | `config.properties` per module (Spring's `application.properties` for the read API); every key overridable by environment variable | [ADR-0013](adr/0013-env-vars-for-secrets.md), [ADR-0034](adr/0034-docker-compose-kraft-java21.md) |
| Secrets | The pipeline needs none: every source is public. Alertmanager's notification secrets are read from gitignored files, never from committed config; Grafana has no default password | [ADR-0013](adr/0013-env-vars-for-secrets.md), [ADR-0045](adr/0045-metrics-and-alerting.md) |
| Security | Every published port bound to `127.0.0.1`; containers run as non-root; the read API sends a strict CSP (`'self'` only, no inline code), `nosniff`, no framing, no referrer; Dependabot updates Maven, Actions (pinned by SHA) and images. The model is in [`SECURITY.md`](../SECURITY.md) | — |
| Serialisation | JSON via `org.json`, one codec in `newsreel-common`; field names pinned by golden tests | [ADR-0005](adr/0005-json-wire-format.md), [ADR-0031](adr/0031-shared-module-owns-wire-codec.md) |
| Metrics and alerting | Micrometer in every service; Prometheus with 11 unit-tested alert rules (2 on the backup, [ADR-0053](adr/0053-backup-metrics-and-alerts.md)); Alertmanager (Discord optional); a provisioned Grafana dashboard | [ADR-0045](adr/0045-metrics-and-alerting.md) |
| Logging | SLF4J with Logback, to stdout; read with `docker compose logs`, rotated at 3 × 10 MB per service. No aggregation | — |
| Tracing | None: two hops and no fan-out | — |
| Lifecycle | A JVM shutdown hook in each process: producers flush and close; consumers `wakeup()` and close. Every long-running service has a health check and a memory cap (512 MB for the application JVMs, which use a 256 MB heap) | — |
| Build | Maven multi-module, Java 21, one `mvn clean install` | [ADR-0024](adr/0024-parent-pom-and-shared-module.md), [ADR-0029](adr/0029-java-21-and-dependency-refresh.md) |
| Packaging | One multi-stage `Dockerfile`, three runtime images (`kafka-producer`, `stream-processor`, `read-api`), run by `docker-compose.yml` | [ADR-0034](adr/0034-docker-compose-kraft-java21.md) |
| Testing | JUnit unit tests per module (codec round trips, parsers, matching, the commit loop on `MockConsumer`, the read API on Spring's test slice); `promtool` tests for every alert rule | — |
| Continuous integration | `CI`: build, tests, monitoring config checks. `End-to-end`: the whole stack in GitHub Actions, checked in 12 stages (including a failed backup that must alert, and a backup restored over emptied tables), on code changes and weekly | [ADR-0040](adr/0040-end-to-end-checks-in-github-actions.md) |

---

## 11. Quality attributes

| Attribute | Target | Achieved | Evidence |
|---|---|---|---|
| Ingestion latency | Near-real-time | News: within one poll interval (15 min), then sub-second matching. Index: daily | `news.pollMinutes`; `poll(500 ms)` |
| Serving latency | < 100 ms per read | Single-partition CQL reads | §6.2 |
| Durability | No loss once in Kafka | Met across restarts and Cassandra outages; unprocessable records kept 30 days and replayable | §7.2, end-to-end stage 9 |
| Availability | Best effort | Single node, RF=1; Compose restarts failed services | §9.1 |
| Upstream cost | Independent of the number of actors | One query a day, one conditional GET per feed per poll | [ADR-0033](adr/0033-news-first-rss-ingestion.md) |
| Operability | Failures are noticed without anyone looking | Metrics, 11 tested alerts, Discord notifications, a dashboard, one-command start-up | [ADR-0045](adr/0045-metrics-and-alerting.md), end-to-end stage 10 |
| Evolvability | Contract changes caught before deployment | One shared codec with golden field-name tests; no schema registry | [ADR-0031](adr/0031-shared-module-owns-wire-codec.md); [ADR-0019](adr/0019-avro-and-schema-registry.md) if needed |

---

## 12. Known limitations

Ordered by impact:

1. **Matching is name-based.** The `subject` / `mentioned` labels and the namesake rule
   raised precision on "about this actor" from 60% to 81%
   ([ADR-0039](adr/0039-free-rule-based-role-classifier.md),
   [comparison](news-role-comparison.md)). These are still missed:
   - subjects named only in the summary;
   - namesakes whose counterpart isn't indexed;
   - other spellings and single-word names.
2. **The index favours "notable people who acted".** Ranking is by Wikipedia sitelinks,
   and the index depends on QLever, which has no fallback
   ([ADR-0035](adr/0035-qlever-for-the-actor-index.md)).
3. **Development-grade deployment.**
   - Single node and RF=1.
   - Kafka and Cassandra have no authentication. Compose binds every published port to
     `127.0.0.1` (Docker's publishing bypasses host firewalls such as ufw, so a public
     bind would expose them), and remote access is through an SSH tunnel.
   - The read API has no TLS; serving it publicly needs a reverse proxy in front of it.
4. **Kafka and Cassandra aren't measured.** Their problems surface from the pipeline's
   side (failing writes, lag, `ServiceDown`), but there are no broker, disk or compaction
   metrics.
5. **The end-to-end check depends on live sources.** It queries the real QLever and feeds,
   so their outages can fail it.
6. **No movie data.** There's no filmography or rating source
   ([ADR-0037](adr/0037-remove-imdb8-and-csv-seed-tier.md)).

---

## 13. How it got here

The ADRs hold the full history. In short:

| Stage | Change | ADRs |
|---|---|---|
| Original | A paid, unofficial IMDb API (imdb8) queried per actor; Spark 1.6 consumers in `local[*]`; CSV seed files | 0001–0016 |
| Simplification | Spark replaced by plain Kafka consumers, which also fixed a restart data-loss bug; Java 21; parent POM and a shared wire-contract module | [0026](adr/0026-replace-spark-with-plain-kafka-consumers.md), [0029](adr/0029-java-21-and-dependency-refresh.md), [0031](adr/0031-shared-module-owns-wire-codec.md) |
| News-first | A spike showed actors born today are almost never in today's news, and free per-actor news search is unusable. So: the index from Wikidata, news from RSS, matching done locally; imdb8 removed | [0032](adr/0032-wikidata-actor-index.md), [0033](adr/0033-news-first-rss-ingestion.md), [0035](adr/0035-qlever-for-the-actor-index.md)–[0037](adr/0037-remove-imdb8-and-csv-seed-tier.md) |
| Production readiness | End-to-end CI, daily delta refresh, relevance labels, read API, dead letters, metrics and alerting | [0039](adr/0039-free-rule-based-role-classifier.md)–[0045](adr/0045-metrics-and-alerting.md) |
| Hardening | Actors identified by their Wikidata id; the rename to Newsreel; Cassandra driver 4; a daily news backup, with metrics and alerts on it | [0046](adr/0046-wikidata-id-as-actor-identity.md)–[0049](adr/0049-daily-news-backup.md), [0053](adr/0053-backup-metrics-and-alerts.md) |
| The site | Search, actor and week pages; the news feed and trending; On this day; typo-tolerant search and a trending score that favours recent news; stable article times and tie-safe paging | [0050](adr/0050-actor-search-and-ui-release-1.md)–[0052](adr/0052-on-this-day-from-the-search-index.md), [0054](adr/0054-typo-tolerant-search.md)–[0056](adr/0056-stable-article-time-and-tie-safe-paging.md) |
| The record itself | The ADR index, not the files, holds each record's current status | [0057](adr/0057-the-index-holds-the-current-status.md) |

Proposals not pursued are kept in the index as superseded or proposed, with the reason:
Structured Streaming (0018), an asynchronous LLM agent (0025), TMDB as the source (0027)
and per-actor news search (0028). Avro with a schema registry (0019) remains proposed at
low priority. An LLM labelling step (0038) was rejected, and its evaluation harness removed: the
publishers' terms forbid running AI on their content (0091).
