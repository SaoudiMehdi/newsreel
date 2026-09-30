# IMDb Real-Time Streaming Pipeline

A real-time data pipeline that ingests actor and news data from the **IMDb Alternative API**, streams it through **Apache Kafka**, processes it with plain Kafka consumers, and persists it in **Apache Cassandra**.

---

## Table of Contents

- [Architecture](#architecture)
- [Tech Stack](#tech-stack)
- [Project Structure](#project-structure)
- [Modules](#modules)
  - [kafka-producer](#kafka-producer)
  - [stream-processor](#stream-processor)
- [Data Model](#data-model)
- [Kafka Topics](#kafka-topics)
- [Configuration](#configuration)
- [Setup & Run](#setup--run)
- [Known Limitations](#known-limitations)
- [Documentation](#documentation)

---

## Architecture

**Pattern: Kappa architecture** — a single streaming path, no batch layer. Reference data is
bulk-loaded once from CSV; event data flows continuously through Kafka.

| Layer | Technology | Role |
|---|---|---|
| Source | IMDb Alternative API (RapidAPI) | External, request-metered, pull-only |
| Speed layer | Kafka + plain Kafka consumers | Ingestion, enrichment |
| Serving layer | Apache Cassandra | Low-latency point reads by ID |

```
IMDb API ──HTTP──▶ kafka-producer ──▶ ActorTopic ──▶ ActorConsumer ──┐
                          │                                          ├──▶ Cassandra
                          └─────────▶ NewsTopic  ──▶ NewsConsumer ──┘
                                                    (+ tag extraction)
```

**Why this shape.** The upstream API is metered and pull-only, so a fetched record must never be
re-fetched to recover from a downstream failure — Kafka makes the fetch a one-time cost and
decouples the wall-clock scheduler from CPU-bound enrichment. Cassandra's upsert-on-primary-key
semantics make replays idempotent, which is what lets the pipeline rely on at-least-once
delivery instead of exactly-once machinery. There is no batch layer because there is no
re-readable master dataset to recompute from.

📖 **Full architecture** — C4 context/container/component views, runtime sequences, delivery
semantics, failure modes, scaling model, quality attributes and known limitations:
**[`docs/architecture.md`](docs/architecture.md)**

📋 **Architecture decisions** — why each choice was made, what was rejected, and what it costs:
**[`docs/adr/`](docs/adr/README.md)** (35 records; the index marks which are in force, proposed, or superseded).

---

## Tech Stack

| Technology | Version | Role |
|---|---|---|
| Java | 21 | Application language (ADR-0029) |
| Apache Kafka | 4.0.2 | Distributed message broker + plain consumer client (ADR-0026, ADR-0029) |
| Apache Cassandra | 3.x | Distributed NoSQL database |
| Cassandra Java Driver | 3.11.5 | Cassandra client — EOL, migration tracked in [ADR-0030](docs/adr/0030-datastax-driver-4-migration.md) |
| Unirest | 1.4.9 | HTTP client — abandoned coordinates, not upgraded (these clients are retired outright by [ADR-0027](docs/adr/0027-tmdb-as-sole-data-provider.md)) |
| org.json | 20250107 | Kafka wire-format codec (`imdb-common`) and API response parsing |
| Jackson Databind | 2.18.11 | Not used by our code: a runtime dependency of the Cassandra driver 3.x, version-pinned via the Jackson BOM |
| OpenCSV | 5.10 | CSV parsing |
| SLF4J + Logback | 2.0.16 / 1.5.12 | Structured logging |
| Maven | 3.x | Multi-module build; every version managed in the root `pom.xml` (ADR-0024, ADR-0031) |

> Spark 1.6.2/Scala 2.10 was removed per [ADR-0026](docs/adr/0026-replace-spark-with-plain-kafka-consumers.md) — it
> was doing no distributed work, and removing it fixed the restart-data-loss gap as a side effect. The module was
> renamed from `spark-processor` to `stream-processor` accordingly.

---

## Project Structure

```
imdb-streaming-pipeline/
│
├── pom.xml                          # Parent POM — modules, versions, plugin config (ADR-0024)
├── Dockerfile                       # One Maven build stage, two Java 21 runtime images (ADR-0034)
├── docker-compose.yml               # Local stack: Kafka (KRaft), Cassandra, init jobs, consumers
│
├── imdb-common/                     # Maven module — shared wire contract + config
│   └── src/
│       ├── main/java/com/imdb/common/
│       │   ├── config/AppConfig.java              # config.properties loader (one copy)
│       │   ├── contract/{ActorFields,NewsFields}  # JSON field-name constants
│       │   ├── contract/Topics.java               # Topic names + shared defaults
│       │   └── model/{Actor,News}.java            # Wire models with toJson()/fromJson()
│       └── test/java/…/WireFormatTest.java        # Producer → consumer round trip
│
├── kafka-producer/                  # Maven module — data ingestion
│   └── src/main/java/
│       ├── ProducerApplication.java # Entry point
│       ├── IndexSync.java           # Entry point — actor index from Wikidata via QLever (ADR-0032/0035)
│       ├── index/                   # WikidataActorQuery, SparqlClient, ActorIndexParser
│       ├── ActorProducer.java       # Kafka producer — actor events
│       ├── NewsProducer.java        # Kafka producer — news events (main loop)
│       ├── api/
│       │   ├── ImdbApiClient.java   # HTTP client with retry + key rotation
│       │   ├── DataSeedRunner.java  # Utility to seed static CSV data
│       │   ├── actor/
│       │   │   ├── ActorBiographyClient.java    # GET /actors/get-bio
│       │   │   ├── ActorBornTodayClient.java    # GET /actors/list-born-today
│       │   │   ├── ActorNewsClient.java         # GET /actors/get-all-news
│       │   │   ├── ActorKnownForClient.java     # GET /actors/get-known-for
│       │   │   ├── FilmographyClient.java       # GET /actors/get-all-filmography
│       │   │   └── PopularCelebsClient.java     # GET /actors/list-most-popular-celebs
│       │   └── movie/
│       │       ├── MovieMetadataClient.java     # GET /title/get-meta-data
│       │       ├── MovieRatingClient.java       # GET /title/get-ratings
│       │       ├── TopRatedMoviesClient.java    # GET /title/get-top-rated-movies
│       │       ├── SimilarMoviesClient.java     # GET /title/get-more-like-this
│       │       ├── ComingSoonTvShowsClient.java # GET /title/get-coming-soon-tv-shows
│       │       └── PopularGenresClient.java     # GET /title/list-popular-genres
│       ├── util/
│       │   ├── Movie.java        # Movie domain model (producer-only, not on the wire)
│       │   └── SimpleDate.java   # Date wrapper (month/day comparison)
│       └── work/
│           ├── ApiKeyRotator.java # Rotates API keys on rate limit
│           └── NewsGetter.java    # Legacy news fetching utility
│
├── stream-processor/                 # Maven module — stream processing
│   └── src/main/java/
│       ├── ActorConsumer.java       # Plain Kafka consumer — ActorTopic → Cassandra
│       ├── NewsConsumer.java        # Plain Kafka consumer — NewsTopic → tag extraction → Cassandra
│       └── cassandra/
│           ├── SchemaInitializer.java  # Entry point — creates keyspace + tables + seeds data
│           ├── CassandraConnector.java # Cluster connection (AutoCloseable)
│           ├── KeyspaceCreator.java    # CREATE KEYSPACE
│           ├── TableCreator.java       # CREATE TABLE
│           └── CsvDataLoader.java      # Bulk load from CSV files
│
├── docs/
│   ├── architecture.md              # Global architecture — C4 views, semantics, limitations
│   └── adr/                         # Architecture decision records (0001–0035)
│       ├── README.md                # Index + how to write one
│       └── 0000-template.md
│
├── .gitattributes
└── README.md
```

---

## Modules

### imdb-common

The Kafka wire contract and the shared config loader. Both deployables depend on it.

- `Actor` / `News` carry their own codec. The producer publishes `toJson()`, and the
  consumers parse with `fromJson()`, so both sides run the same code and a field rename
  can't silently break one of them (ADR-0031)
- `WireFormatTest` round-trips both models and pins the literal field names. Changing one
  would break records already on the topic, so it fails the build
- `AppConfig` loads the running module's own `config.properties`; `imdb-common` ships none
- Only dependency: `org.json`. Keep it small: any change here rebuilds both deployables

### kafka-producer

Responsible for data ingestion: the actor index from Wikidata, and news from the IMDb
Alternative API (being replaced, see [ADR-0033](docs/adr/0033-news-first-rss-ingestion.md)).

**Actor index (`IndexSync`, run daily):** one SPARQL query to [QLever](https://qlever.dev)
(live Wikidata) returns every person with an actor occupation, an IMDb id, a full birth
date and at least `index.minSitelinks` Wikipedia sitelinks: about 79,000 people, in 6–13 s.
Each one is published to the compacted `ActorTopic`, keyed by IMDb id. A truncated or
inconsistent response is rejected as a whole, and nothing is published.
`--dry-run` fetches and parses without Kafka
([ADR-0032](docs/adr/0032-wikidata-actor-index.md), [ADR-0035](docs/adr/0035-qlever-for-the-actor-index.md)).

**Real-time flow (streaming):**
1. `ProducerApplication` starts `NewsProducer` in a dedicated thread with a JVM shutdown hook
2. `NewsProducer` loads actors born on today's date from a local CSV cache
3. If fewer than 6 actors are found, it calls `ActorBornTodayClient` to fetch the remainder from the API
4. New actors are published to `ActorTopic` via `ActorProducer` and saved to the local CSV
5. Recent news for each actor is fetched via `ActorNewsClient` and indexed by publish time (HH:mm)
6. Every second the loop checks the current time — when a scheduled minute matches, the corresponding news batch is sent to `NewsTopic`

**Static data flow (seed):**
`DataSeedRunner` orchestrates one-off API calls to populate CSV files:

| Client | Output CSV |
|---|---|
| `PopularCelebsClient` | `actor/mostPopularCelebs.csv` |
| `TopRatedMoviesClient` | `movie/topRatedMovies.csv` |
| `FilmographyClient` | `movie_actor/allFilmography.csv` |
| `ActorKnownForClient` | `movie_actor/actorKnownFor.csv` |
| `MovieMetadataClient` | `movie/knownMovies.csv` |

Paths come from the `csv.*` keys in `config.properties`, read through `util.CsvPaths`. Each
step rebuilds its file from scratch. The prune steps (`deleteMoviesNotInList`,
`deleteCelebsWithoutMovie`) filter the canonical files in place. All of these writes go
through `util.CsvFiles.replace()` (temp file + atomic move), so an interrupted run leaves
the previous file intact.

---

### stream-processor

Responsible for consuming Kafka events, transforming them, and persisting to Cassandra.

**ActorConsumer** — plain `KafkaConsumer` loop on `ActorTopic`:
- Deserializes JSON `→` Actor fields
- Inserts into `imdb_keyspace2.actors`
- Commits the offset only after the write succeeds (ADR-0026)

**NewsConsumer** — plain `KafkaConsumer` loop on `NewsTopic`:
- Deserializes JSON `→` News fields
- Runs `processBody()`: tokenizes article body, removes stopwords, ranks word frequency, keeps top 10 as comma-separated `common_words` (tags) — a working placeholder, see ADR-0028
- Inserts into `imdb_keyspace2.newsTable`
- Commits the offset only after the write succeeds (ADR-0026)

**Tag extraction algorithm (`processBody`):**
```
article body
     │
     ▼
Lowercase + split on non-alpha characters
     │
     ▼
Remove stopwords (429 entries from stopwords.txt)
     │
     ▼
Count word frequency
     │
     ▼
Sort by frequency descending
     │
     ▼
Take top 10 → stored as "common_words" in Cassandra
```

**SchemaInitializer** — one-off setup:
```
KeyspaceCreator → TableCreator → CsvDataLoader
```

---

## Data Model

### Cassandra Keyspace: `imdb_keyspace2`

#### `actors`
| Column | Type | Description |
|---|---|---|
| `idActor` (PK) | text | IMDb actor ID (e.g. `nm0000123`) |
| `name` | text | Full name |
| `birthDate` | text | ISO date string |
| `birthPlace` | text | City, country (imdb8 records only) |
| `gender` | text | `male` / `female` (imdb8 records only) |
| `wikidataId` | text | Wikidata item, e.g. `Q132616` (index records only) |
| `deathDate` | text | ISO date, if deceased (index records only) |
| `sitelinks` | text | Wikipedia sitelink count, the notability measure (index records only) |
| `tmdbId` | text | TMDB person id, kept for later enrichment (index records only) |

Each record writes only the fields it carries, so the two sources never blank each other out.

#### `actors_by_birthday`
| Column | Type | Description |
|---|---|---|
| `monthDay` (partition key) | text | `MM-DD` |
| `sitelinks` (clustering, DESC) | int | Notability; an `int` so it sorts numerically |
| `idActor` (clustering) | text | IMDb actor ID |
| `name`, `birthDate`, `deathDate` | text | Denormalised for the birthday view |

`SELECT * FROM actors_by_birthday WHERE monthDay = '09-28'` gives today's actors, most
notable first, from one partition ([ADR-0032](docs/adr/0032-wikidata-actor-index.md)).

#### `movies`
| Column | Type | Description |
|---|---|---|
| `idMovie` (PK) | text | IMDb title ID (e.g. `tt0000123`) |
| `rating` | text | IMDb rating (0–10) |
| `title` | text | Movie title |
| `releaseDate` | text | Release date |
| `runningTimeInMinutes` | text | Duration |

#### `topRatedMovies`
| Column | Type | Description |
|---|---|---|
| `idMovie` (PK) | text | IMDb title ID |
| `ranking` | text | Position in top 250 |

#### `actorMovies`
| Column | Type | Description |
|---|---|---|
| `idActor` (PK) | text | IMDb actor ID |
| `idMovie` (PK) | text | IMDb title ID |

#### `newsTable`
| Column | Type | Description |
|---|---|---|
| `id` (PK) | text | News article ID |
| `head` | text | Article headline |
| `body` | text | Full article body |
| `link` | text | Source URL |
| `id_actor` | text | Related actor ID |
| `publishTime` | text | ISO datetime |
| `common_words` | text | Top 10 tags (comma-separated) |

---

## Kafka Topics

| Topic | Producer | Consumer | Message format | Key |
|---|---|---|---|---|
| `ActorTopic` (compacted) | `IndexSync`, `ActorProducer` | `ActorConsumer` | JSON (Actor) | `idActor` |
| `NewsTopic` | `NewsProducer` | `NewsConsumer` | JSON (News) | news `id` |

**Actor JSON example:**
```json
{
  "id": "nm0000123",
  "name": "Tom Hanks",
  "birthDate": "1956-07-09",
  "birthPlace": "Concord, California, USA",
  "gender": "male"
}
```

**News JSON example:**
```json
{
  "id": "rn1234567",
  "head": "Tom Hanks joins new project",
  "body": "Academy Award winner Tom Hanks...",
  "link": "https://...",
  "publishTime": "2024-04-16T14:30:00",
  "id_actor": "nm0000123"
}
```

---

## Configuration

Both modules read from `src/main/resources/config.properties`. Do **not** commit API keys — use environment variables instead.

### kafka-producer — `config.properties`

```properties
kafka.broker=localhost:9092
kafka.topic.actor=ActorTopic
kafka.topic.news=NewsTopic

# API keys — set via environment variables
# export IMDB_API_KEYS=key1,key2,key3
# export IMDB_API_KEY=key1
api.host=imdb8.p.rapidapi.com
api.retry.max=3
api.retry.sleep.seconds=2

csv.actors=src/main/resources/actor/mostPopularCelebs.csv
csv.topRated=src/main/resources/movie/topRatedMovies.csv
csv.movies=src/main/resources/movie/knownMovies.csv
csv.actorMovies=src/main/resources/movie_actor/actorKnownFor.csv
csv.filmography=src/main/resources/movie_actor/allFilmography.csv
actors.max=6

# Actor index (ADR-0032/0035)
index.endpoint=https://qlever.dev/api/wikidata
index.minSitelinks=5
index.timeoutSeconds=120
```

### stream-processor — `config.properties`

```properties
kafka.broker=localhost:9092
kafka.topic.actor=ActorTopic
kafka.topic.news=NewsTopic

# One consumer group per consumer (ADR-0026) — offsets are committed after each write
kafka.consumer.group.actor=imdb-actor-consumer
kafka.consumer.group.news=imdb-news-consumer

cassandra.host=localhost
cassandra.port=9042
# Used by every statement (schema creation, bulk load, both consumers)
cassandra.keyspace=imdb_keyspace2

csv.actors=src/main/resources/actor/mostPopularCelebs.csv
csv.movies=src/main/resources/movie/knownMovies.csv
csv.topRated=src/main/resources/movie/topRatedMovies.csv
csv.actorMovies=src/main/resources/movie_actor/actorKnownFor.csv
stopwords.path=src/main/resources/stopwords.txt
```

---

## Setup & Run

### Option A: Docker Compose

Needs Docker with **about 3 GB of memory available to it** (Kafka and Cassandra are both
JVMs). This has been built and statically validated, but not yet run end-to-end; see
[ADR-0034](docs/adr/0034-docker-compose-kraft-java21.md).

```bash
docker compose up -d --build                    # Kafka (KRaft), topics, Cassandra + seed data, actor index, both consumers
docker compose run --rm index-sync             # refresh the actor index (daily; outbound HTTPS to QLever)
IMDB_API_KEYS=key1,key2 docker compose --profile producer up -d   # also run the producer
docker compose logs -f actor-consumer news-consumer
docker compose down -v                          # stop and delete all data
```

Kafka is on `localhost:9092` and Cassandra on `localhost:9042`, so modules can also be run
from the IDE against this stack. Any `config.properties` key can be overridden with an
environment variable named after it: `kafka.broker` → `KAFKA_BROKER`,
`cassandra.host` → `CASSANDRA_HOST`.

### Option B: manual setup

### Prerequisites

| Tool | Version |
|---|---|
| Java JDK | 21+ |
| Apache Kafka | 3.7+ (4.x runs in KRaft mode, without ZooKeeper) |
| Apache Cassandra | 3.x or 4.x |
| Maven | 3.6+ |

### 1. Set your API keys

```bash
export IMDB_API_KEYS=your_key1,your_key2
```

Get API keys at [rapidapi.com](https://rapidapi.com) → search **IMDb8**.

### 2. Start infrastructure

```bash
# Zookeeper
bin/zookeeper-server-start.sh config/zookeeper.properties

# Kafka broker
bin/kafka-server-start.sh config/server.properties

# Create topics
bin/kafka-topics.sh --create --topic ActorTopic --bootstrap-server localhost:9092 --partitions 3 --replication-factor 1 --config cleanup.policy=compact   # compacted: keeps the latest record per actor
bin/kafka-topics.sh --create --topic NewsTopic  --bootstrap-server localhost:9092 --partitions 3 --replication-factor 1

# Cassandra
cassandra -f
```

### 3. Build

From the repository root. This builds all three modules, runs the wire-format tests, and
installs `imdb-common` into your local Maven repository. The modules need it there before
they can be run from their own directories.

```bash
mvn clean install
```

### 4. Initialize Cassandra schema

```bash
cd stream-processor
mvn compile exec:java -Dexec.mainClass="cassandra.SchemaInitializer"
```

### 5. Run

Run each entry point from its module's directory. The CSV and stopword paths in
`config.properties` are relative to it.


```bash
# Once, then daily — build the actor index from Wikidata (no API key needed)
cd kafka-producer
mvn exec:java -Dexec.mainClass="IndexSync"                       # add -Dexec.args=--dry-run to only fetch and parse

# Terminal 1 — start Kafka producer (real-time streaming)
cd kafka-producer
mvn exec:java -Dexec.mainClass="ProducerApplication"

# Terminal 2 — start the actor consumer (plain Kafka consumer, no Spark — ADR-0026)
cd stream-processor
mvn exec:java -Dexec.mainClass="ActorConsumer"

# Terminal 3 — start the news consumer (plain Kafka consumer, no Spark — ADR-0026)
cd stream-processor
mvn exec:java -Dexec.mainClass="NewsConsumer"
```

### 6. (Optional) Seed static data

```bash
cd kafka-producer
mvn exec:java -Dexec.mainClass="api.DataSeedRunner"
```
Uncomment the desired steps inside `DataSeedRunner.main()` before running.

---

## Known Limitations

The most important ones, stated plainly. Full list with analysis in
[`docs/architecture.md §12`](docs/architecture.md#12-known-limitations).

**Resolved** (were listed here until ADR-0026/ADR-0029 landed): consumer restarts no longer
lose data, there's no shared checkpoint directory, Cassandra writes no longer funnel through
one driver thread, and Spark/Scala 2.10/the old Kafka client are gone entirely.

1. **No "news by actor" query path** — `newsTable` is keyed by article ID only.
   → [ADR-0008](docs/adr/0008-cassandra-query-first-data-model.md)
2. **The Cassandra driver is still the EOL 3.x line** — deliberately not upgraded alongside
   everything else; it's a full API rewrite, not a version bump.
   → [ADR-0030](docs/adr/0030-datastax-driver-4-migration.md)
3. **Records that can't be decoded are logged and skipped**, with no dead-letter path. (Cassandra failures are retried with backoff; nothing commits past them.)
4. **No integration tests, and no metrics.** Unit tests cover the wire format, CSV writes and the consumer commit/retry loop.

---

## Documentation

| Document | Contents |
|---|---|
| [`docs/architecture.md`](docs/architecture.md) | Why the architecture exists, C4 views, runtime sequences, data architecture, delivery semantics, failure modes, scaling model, quality attributes, known limitations, target architecture |
| [`docs/adr/`](docs/adr/README.md) | 35 architecture decision records |

### Already implemented

| Change | ADR |
|---|---|
| Drop Spark → plain Kafka consumers (fixes the restart gap as a side effect) | [0026](docs/adr/0026-replace-spark-with-plain-kafka-consumers.md) |
| Java 21 + dependency refresh (Kafka client, Jackson, SLF4J, Logback, OpenCSV, org.json) | [0029](docs/adr/0029-java-21-and-dependency-refresh.md) |
| Parent POM + shared `imdb-common` module: one wire-format codec, one `AppConfig`, one build command | [0024](docs/adr/0024-parent-pom-and-shared-module.md), as amended by [0031](docs/adr/0031-shared-module-owns-wire-codec.md) |

### Planned work

**A full redesign (v2) is proposed** — see [`docs/architecture.md §14`](docs/architecture.md#14-the-v2-redesign-proposed-full-rewrite),
revised in [§14.6](docs/architecture.md#146-revision-after-the-data-source-spike-proposed-2026-09-28)
after a data-source spike. Scope stays personal/non-commercial. The plan is now
**news-first**: build the actor index from Wikidata, collect news continuously from
entertainment RSS feeds, and match actors locally. "Born today" becomes a read over the
collected history. This replaces the earlier TMDB + per-actor news search + LLM plan
([0027](docs/adr/0027-tmdb-as-sole-data-provider.md), [0028](docs/adr/0028-general-news-api-with-inline-relevance-agent.md)).

| Order | Change | ADR |
|---|---|---|
| 1 | Docker Compose: local Kafka + Cassandra in one command — **written, not yet run end-to-end** | [0021](docs/adr/0021-docker-compose-local-environment.md), as amended by [0034](docs/adr/0034-docker-compose-kraft-java21.md) |
| 2 | Actor index and birthdays from Wikidata; compacted `ActorTopic`; `actors_by_birthday` — **built (IndexSync via QLever), not yet run end-to-end**; `NewsProducer` still picks actors the old way until 0033 | [0032](docs/adr/0032-wikidata-actor-index.md), as amended by [0035](docs/adr/0035-qlever-for-the-actor-index.md) |
| 3 | News-first: RSS `FeedPoller` → `NewsMatcher` → `news_by_actor`; retire the imdb8 clients and CSV tier | [0033](docs/adr/0033-news-first-rss-ingestion.md) |
| — | Migrate to the DataStax Java Driver 4.x — not urgent, tracked so it isn't forgotten | [0030](docs/adr/0030-datastax-driver-4-migration.md) |
| deferred | LLM relevance call inside `NewsMatcher`, only if measured precision is poor | [0028](docs/adr/0028-general-news-api-with-inline-relevance-agent.md) |
| deferred | Dead-letter topic | [0020](docs/adr/0020-dead-letter-topic.md) |
| deferred | Prometheus + Grafana | [0023](docs/adr/0023-observability-stack.md) |
| deferred | Spring Boot read API | [0022](docs/adr/0022-read-api-over-cassandra.md) |

**Superseded by the above:** [0018](docs/adr/0018-migrate-to-structured-streaming.md) (Structured
Streaming — no longer pursued now that Spark is being dropped, not upgraded) and
[0025](docs/adr/0025-llm-news-enrichment-agent.md) (the async, cache-gated agent — right-sized
down to the inline version). [0019](docs/adr/0019-avro-and-schema-registry.md) (Avro + Schema
Registry) stays proposed but lower priority, since the shared-module route above gets most of its
safety value for far less cost.

Also outstanding, not warranting an ADR: unit tests, and renaming the repository to
`imdb-streaming-pipeline`.
