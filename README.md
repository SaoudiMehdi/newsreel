# IMDb Real-Time Streaming Pipeline

A real-time data pipeline that builds an index of notable actors from **Wikidata**, collects entertainment news continuously from public **RSS feeds**, streams both through **Apache Kafka**, matches articles to actors with plain Kafka consumers, and serves "news by actor" and "born today" from **Apache Cassandra**. No API key is needed.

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

**Pattern: Kappa architecture**, news-first: a single streaming path with no batch layer.
The actor index and the news both flow through Kafka, and Cassandra is a projection of the
topics.

| Layer | Technology | Role |
|---|---|---|
| Sources | Wikidata (via QLever SPARQL), entertainment RSS feeds | Public, no key; pulled in bulk, not per actor |
| Speed layer | Kafka + plain Kafka consumers | Ingestion, matching |
| Serving layer | Apache Cassandra | Single-partition reads: news by actor, actors by birthday |

```
Wikidata (QLever) ──IndexSync, daily──▶ ActorTopic (compacted) ──▶ ActorConsumer ──▶ actors, actors_by_birthday
                                               │
                                               └──▶ name index (in memory) ──┐
RSS feeds ──FeedPoller, every 15 min──▶ NewsTopic ──────────────────────▶ NewsMatcher ──▶ news, news_by_actor
```

**Why this shape.** Every external call scales with the number of *sources* (one index query,
a handful of feeds), not the number of actors, so tracking 80,000 actors costs the same as
tracking 6. Kafka keeps what was fetched: a downstream failure costs a replay, never a
re-fetch, and the compacted `ActorTopic` can rebuild the index from scratch. Cassandra's
upsert-on-primary-key semantics make replays idempotent, which is what lets the pipeline
rely on at-least-once delivery instead of exactly-once machinery. "Born today" is a read
over collected history, not a trigger for fetching ([ADR-0033](docs/adr/0033-news-first-rss-ingestion.md)).

📖 **Full architecture** — C4 context/container/component views, runtime sequences, delivery
semantics, failure modes, scaling model, quality attributes and known limitations:
**[`docs/architecture.md`](docs/architecture.md)**

📋 **Architecture decisions** — why each choice was made, what was rejected, and what it costs:
**[`docs/adr/`](docs/adr/README.md)** (36 records; the index marks which are in force, proposed, or superseded).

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
│       │   ├── contract/{ActorFields,ArticleFields,NewsFields}  # JSON field-name constants
│       │   ├── contract/Topics.java               # Topic names + shared defaults
│       │   └── model/{Actor,Article,News}.java    # Wire models with toJson()/fromJson() (News: legacy imdb8)
│       └── test/java/…/*WireFormatTest.java       # Producer → consumer round trips
│
├── kafka-producer/                  # Maven module — data ingestion
│   └── src/main/java/
│       ├── ProducerApplication.java # Entry point — runs FeedPoller
│       ├── IndexSync.java           # Entry point — actor index from Wikidata via QLever (ADR-0032/0035)
│       ├── index/                   # WikidataActorQuery, SparqlClient, ActorIndexParser
│       ├── FeedPoller.java          # RSS/Atom feeds → NewsTopic every 15 min (ADR-0033/0036)
│       ├── feed/                    # FeedFetcher (conditional GET), FeedParser (RSS + Atom), SeenArticles
│       ├── KafkaProducers.java      # The one producer configuration (idempotent, acks=all)
│       ├── api/                     # Legacy imdb8 clients: only DataSeedRunner uses them now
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
│       ├── NewsMatcher.java         # NewsTopic → match against the actor index → news, news_by_actor
│       ├── consumer/CommitAfterWriteLoop.java # Shared poll → handle → commit loop (retry vs skip)
│       ├── matcher/                 # NameIndex, Tokens, ActorIndexLoader (index from ActorTopic)
│       └── cassandra/
│           ├── SchemaInitializer.java  # Entry point — creates keyspace + tables + seeds data
│           ├── CassandraConnector.java # Cluster connection (AutoCloseable)
│           ├── KeyspaceCreator.java    # CREATE KEYSPACE
│           ├── TableCreator.java       # CREATE TABLE (+ adds new columns to existing tables)
│           ├── BirthdayKey.java        # actors_by_birthday key + stale-row detection
│           └── CsvDataLoader.java      # Bulk load from CSV files
│
├── docs/
│   ├── architecture.md              # Global architecture — C4 views, semantics, limitations
│   └── adr/                         # Architecture decision records (0001–0036)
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

Responsible for data ingestion: the actor index from Wikidata, and news from RSS feeds.

**Actor index (`IndexSync`, run daily):** one SPARQL query to [QLever](https://qlever.dev)
(live Wikidata) returns every person with an actor occupation, an IMDb id, a full birth
date and at least `index.minSitelinks` Wikipedia sitelinks: about 79,000 people, in 6–13 s.
Each one is published to the compacted `ActorTopic`, keyed by IMDb id. A truncated or
inconsistent response is rejected as a whole, and nothing is published.
`--dry-run` fetches and parses without Kafka
([ADR-0032](docs/adr/0032-wikidata-actor-index.md), [ADR-0035](docs/adr/0035-qlever-for-the-actor-index.md)).

**News (`FeedPoller`, run continuously by `ProducerApplication`):** every `news.pollMinutes`
(15), it fetches each feed in `news.feeds` and publishes each new article to `NewsTopic`,
keyed by a hash of its link ([ADR-0033](docs/adr/0033-news-first-rss-ingestion.md),
[ADR-0036](docs/adr/0036-feedpoller-and-newsmatcher.md)).
- Conditional requests (ETag / Last-Modified): an unchanged feed costs a 304.
- RSS 2.0 and Atom, with DOCTYPEs refused (XXE-safe). HTML is stripped, and only the title,
  summary (capped at 1,000 characters) and link are kept, never the article body.
- The last 20,000 published article ids are remembered, so a feed's items aren't republished
  every poll.
- One failing feed is logged and skipped; the others carry on.
- `--once --dry-run` polls once and prints, without Kafka.

No actor is looked up here: matching happens downstream, in `NewsMatcher`.

**Legacy seed data (`DataSeedRunner`, imdb8 API, needs `IMDB_API_KEYS`):** one-off API calls
that populate the CSVs `SchemaInitializer` loads. Nothing in the live pipeline uses the imdb8
API any more; this is due to be removed:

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

Both consumers run through `CommitAfterWriteLoop`. An offset is committed only after its write
succeeds. A Cassandra failure rewinds and pauses the partition, then retries with backoff.
Only a record that can't be decoded is skipped.

**ActorConsumer**, on `ActorTopic`:
- Upserts `actors`, writing only the fields each record carries.
- Maintains `actors_by_birthday`, deleting the stale row when an actor's sitelinks or birth
  date change ([ADR-0035](docs/adr/0035-qlever-for-the-actor-index.md)).

**NewsMatcher**, on `NewsTopic` ([ADR-0036](docs/adr/0036-feedpoller-and-newsmatcher.md)):
- Loads the actor names into memory from the compacted `ActorTopic`, and keeps them updated.
- Matches each article's title and summary against every actor. Both the text and the names
  are split into words, and every run of 2–6 consecutive words is looked up, so the cost
  grows with the article, not with the ~78,000 matchable names.
- Matching is case-sensitive and whole-word. "Pugh's" matches "Pugh", "J.T. Walsh" matches
  "J. T. Walsh", and single-word names are skipped.
- Writes matched articles to `news` and `news_by_actor`. Unmatched articles stay in Kafka
  only, so they can be re-matched later.

Matching only on names has two known gaps. An article that merely *mentions* an actor is
filed under them, and two actors who share a name both get it. Headlines using a spelling
other than the index label are missed.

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

#### `news`
| Column | Type | Description |
|---|---|---|
| `id` (PK) | text | SHA-256 of the article link |
| `link` | text | Article URL |
| `title` | text | Headline |
| `summary` | text | Feed description, HTML stripped, at most 1,000 characters |
| `source` | text | Feed host, e.g. `variety.com` |
| `publishedAt` | text | ISO-8601 UTC |

Only articles that matched at least one actor are stored.

#### `news_by_actor`
| Column | Type | Description |
|---|---|---|
| `idActor` (partition key) | text | IMDb actor ID |
| `publishedAt` (clustering, DESC) | text | ISO-8601 UTC, so it sorts chronologically |
| `newsId` (clustering) | text | `news.id` |
| `title`, `link`, `source` | text | Denormalised for the listing |

`SELECT * FROM news_by_actor WHERE idActor = 'nm0004266' LIMIT 10` gives an actor's latest
articles from one partition.

`newsTable` (imdb8 news with word-frequency tags) is no longer created or written. Existing
data is left in place.

---

## Kafka Topics

| Topic | Producer | Consumer | Message format | Key |
|---|---|---|---|---|
| `ActorTopic` (compacted) | `IndexSync` | `ActorConsumer`; `NewsMatcher` (index loader) | JSON (Actor) | IMDb id |
| `NewsTopic` | `FeedPoller` | `NewsMatcher` | JSON (Article) | SHA-256 of the link |

**Actor JSON example** (an index record; only `id`, `name` and `birthDate` are required):
```json
{
  "id": "nm0004266",
  "name": "Anne Hathaway",
  "birthDate": "1982-11-12",
  "wikidataId": "Q36301",
  "sitelinks": 113,
  "tmdbId": "1813"
}
```

**Article JSON example** (only `id`, `link` and `title` are required):
```json
{
  "id": "5f1c…e9a2",
  "link": "https://variety.com/2026/film/news/…",
  "title": "Kristen Stewart, Riley Keough and Wagner Moura to Star in Olivier Assayas' Next Film",
  "summary": "…",
  "source": "variety.com",
  "publishedAt": "2026-09-30T18:05:12Z"
}
```

---

## Configuration

Both modules read `src/main/resources/config.properties`. Any key can be overridden by an
environment variable named after it: `kafka.broker` → `KAFKA_BROKER`, `news.pollMinutes` →
`NEWS_POLLMINUTES`. The live pipeline needs **no API key**. `IMDB_API_KEYS` is only used by
the legacy `DataSeedRunner`, and never goes in a properties file.

### kafka-producer — `config.properties`

```properties
kafka.broker=localhost:9092
kafka.topic.actor=ActorTopic
kafka.topic.news=NewsTopic

# Actor index (ADR-0032/0035): IndexSync queries Wikidata through QLever
index.endpoint=https://qlever.dev/api/wikidata
index.minSitelinks=5
index.timeoutSeconds=120

# News (ADR-0033/0036): FeedPoller polls these feeds (comma-separated) every news.pollMinutes
news.feeds=https://variety.com/feed/,https://deadline.com/feed/,https://www.hollywoodreporter.com/feed/,https://www.indiewire.com/feed/,https://collider.com/feed/,https://screenrant.com/feed/,https://www.etonline.com/news/rss
news.pollMinutes=15

# Legacy imdb8 seed data (DataSeedRunner only); keys come from IMDB_API_KEYS / IMDB_API_KEY
api.host=imdb8.p.rapidapi.com
api.retry.max=3
api.retry.sleep.seconds=2
csv.actors=src/main/resources/actor/mostPopularCelebs.csv
csv.topRated=src/main/resources/movie/topRatedMovies.csv
csv.movies=src/main/resources/movie/knownMovies.csv
csv.actorMovies=src/main/resources/movie_actor/actorKnownFor.csv
csv.filmography=src/main/resources/movie_actor/allFilmography.csv
```

### stream-processor — `config.properties`

```properties
kafka.broker=localhost:9092
kafka.topic.actor=ActorTopic
kafka.topic.news=NewsTopic

# One consumer group per consumer (ADR-0026); offsets are committed after each write
kafka.consumer.group.actor=imdb-actor-consumer
kafka.consumer.group.news=imdb-news-matcher

cassandra.host=localhost
cassandra.port=9042
# Used by every statement (schema creation, bulk load, both consumers)
cassandra.keyspace=imdb_keyspace2

# Seed data loaded by SchemaInitializer
csv.actors=src/main/resources/actor/mostPopularCelebs.csv
csv.movies=src/main/resources/movie/knownMovies.csv
csv.topRated=src/main/resources/movie/topRatedMovies.csv
csv.actorMovies=src/main/resources/movie_actor/actorKnownFor.csv
```

---

## Setup & Run

### Option A: Docker Compose

Needs Docker with **about 3 GB of memory available to it** (Kafka and Cassandra are both
JVMs), and outbound HTTPS. This has been built and statically validated, but not yet run
end-to-end; see [ADR-0034](docs/adr/0034-docker-compose-kraft-java21.md).

```bash
docker compose up -d --build        # everything: Kafka (KRaft), topics, Cassandra + seed data,
                                    # actor index, feed poller, actor consumer, news matcher
docker compose run --rm index-sync  # refresh the actor index (daily)
docker compose logs -f news-matcher
docker compose down -v              # stop and delete all data
```

Kafka is on `localhost:9092` and Cassandra on `localhost:9042`, so modules can also be run
from the IDE against this stack.

### Option B: manual setup

#### Prerequisites

| Tool | Version |
|---|---|
| Java JDK | 21+ |
| Apache Kafka | 3.7+ (4.x runs in KRaft mode, without ZooKeeper) |
| Apache Cassandra | 3.x or 4.x |
| Maven | 3.6+ |

#### 1. Start Kafka and Cassandra, and create the topics

```bash
bin/kafka-topics.sh --create --topic ActorTopic --bootstrap-server localhost:9092 --partitions 3 --replication-factor 1 --config cleanup.policy=compact   # compacted: keeps the latest record per actor
bin/kafka-topics.sh --create --topic NewsTopic  --bootstrap-server localhost:9092 --partitions 3 --replication-factor 1
```

#### 2. Build

From the repository root. This builds all three modules, runs the tests, and installs
`imdb-common` into your local Maven repository; the modules need it there before they can
be run from their own directories.

```bash
mvn clean install
```

#### 3. Initialize the Cassandra schema

```bash
cd stream-processor
mvn compile exec:java -Dexec.mainClass="cassandra.SchemaInitializer"
```

#### 4. Run

Run each entry point from its module's directory; the seed CSV paths in
`config.properties` are relative to it.

```bash
# Consumers first (each in its own terminal)
cd stream-processor && mvn exec:java -Dexec.mainClass="ActorConsumer"
cd stream-processor && mvn exec:java -Dexec.mainClass="NewsMatcher"   # waits until the actor index is loaded

# The actor index: once, then daily
cd kafka-producer && mvn exec:java -Dexec.mainClass="IndexSync"

# The feed poller: continuously
cd kafka-producer && mvn exec:java -Dexec.mainClass="ProducerApplication"
```

Checks that need neither Kafka nor Cassandra:

```bash
cd kafka-producer
mvn exec:java -Dexec.mainClass="IndexSync"  -Dexec.args="--dry-run"          # fetch + parse the index
mvn exec:java -Dexec.mainClass="FeedPoller" -Dexec.args="--once --dry-run"   # poll the feeds once
```

#### 5. (Optional, legacy) Re-seed static data from the imdb8 API

```bash
cd kafka-producer
mvn exec:java -Dexec.mainClass="api.DataSeedRunner"
```
Needs `IMDB_API_KEYS` (from [rapidapi.com](https://rapidapi.com), **IMDb8**). Uncomment the
desired steps inside `DataSeedRunner.main()` before running. Due to be removed with the imdb8 clients.

---

## Known Limitations

The most important ones, stated plainly. Full list with analysis in
[`docs/architecture.md §12`](docs/architecture.md#12-known-limitations).

**Resolved:** consumer restarts no longer lose data, Spark and the old Kafka client are
gone, failed writes are retried instead of skipped, and there is now a "news by actor"
query (`news_by_actor`).

1. **Nothing here has run end-to-end yet.** Every component is unit-tested, and the index
   and feeds have been checked live without Kafka. But no full run against Kafka and
   Cassandra has happened yet ([ADR-0034](docs/adr/0034-docker-compose-kraft-java21.md)).
2. **Name matching is name-only.** Mentions count as matches, namesakes can't be told
   apart, other spellings are missed, and single-word names are skipped
   ([ADR-0036](docs/adr/0036-feedpoller-and-newsmatcher.md)).
3. **The actor index favours "notable people who acted"**, so politicians outrank actors by
   sitelinks, and it depends on QLever, a research service with no uptime guarantee
   ([ADR-0035](docs/adr/0035-qlever-for-the-actor-index.md)).
4. **The Cassandra driver is still the EOL 3.x line**. It's a full API rewrite, not a
   version bump. → [ADR-0030](docs/adr/0030-datastax-driver-4-migration.md)
5. **Records that can't be decoded are logged and skipped**, with no dead-letter path.
   Cassandra failures are retried with backoff, and nothing commits past them.
6. **No integration tests, no metrics, and `IndexSync` isn't scheduled** (run it daily by hand).

---

## Documentation

| Document | Contents |
|---|---|
| [`docs/architecture.md`](docs/architecture.md) | Why the architecture exists, C4 views, runtime sequences, data architecture, delivery semantics, failure modes, scaling model, quality attributes, known limitations, target architecture |
| [`docs/adr/`](docs/adr/README.md) | 36 architecture decision records |

### Already implemented

| Change | ADR |
|---|---|
| Drop Spark → plain Kafka consumers (fixes the restart gap as a side effect) | [0026](docs/adr/0026-replace-spark-with-plain-kafka-consumers.md) |
| Java 21 + dependency refresh (Kafka client, Jackson, SLF4J, Logback, OpenCSV, org.json) | [0029](docs/adr/0029-java-21-and-dependency-refresh.md) |
| Parent POM + shared `imdb-common` module: one wire-format codec, one `AppConfig`, one build command | [0024](docs/adr/0024-parent-pom-and-shared-module.md), as amended by [0031](docs/adr/0031-shared-module-owns-wire-codec.md) |
| Docker Compose: the whole pipeline in one command (**not yet run end-to-end**) | [0021](docs/adr/0021-docker-compose-local-environment.md), as amended by [0034](docs/adr/0034-docker-compose-kraft-java21.md) |
| Actor index and birthdays from Wikidata via QLever: compacted `ActorTopic`, `actors_by_birthday` | [0032](docs/adr/0032-wikidata-actor-index.md), as amended by [0035](docs/adr/0035-qlever-for-the-actor-index.md) and [0036](docs/adr/0036-feedpoller-and-newsmatcher.md) (`mul` labels) |
| News-first: RSS `FeedPoller` → `NewsTopic` → `NewsMatcher` → `news`, `news_by_actor`; `NewsProducer`, `NewsConsumer` and the tags removed | [0033](docs/adr/0033-news-first-rss-ingestion.md), as implemented by [0036](docs/adr/0036-feedpoller-and-newsmatcher.md) |

### Planned work

The v2 redesign ([`docs/architecture.md §14`](docs/architecture.md#14-the-v2-redesign-proposed-full-rewrite),
revised in [§14.6](docs/architecture.md#146-revision-after-the-data-source-spike-proposed-2026-09-28))
is now built: news-first, with the actor index from Wikidata, news from RSS feeds, and
matching done locally. It replaced the earlier TMDB + per-actor news search + LLM plan
([0027](docs/adr/0027-tmdb-as-sole-data-provider.md), [0028](docs/adr/0028-general-news-api-with-inline-relevance-agent.md)).

| Order | Change | ADR |
|---|---|---|
| 1 | Run the stack end-to-end (on a machine or CI runner with enough memory) | [0034](docs/adr/0034-docker-compose-kraft-java21.md) |
| 2 | Remove the legacy imdb8 clients, `DataSeedRunner`, the CSV tier and the `News` model | [0012](docs/adr/0012-csv-local-cache-tier.md), [0033](docs/adr/0033-news-first-rss-ingestion.md) |
| 3 | Schedule `IndexSync` daily | [0035](docs/adr/0035-qlever-for-the-actor-index.md) |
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
