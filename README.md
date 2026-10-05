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
| Read API | Spring Boot 4.1 (MVC, virtual threads, Actuator) | Read-only JSON and a page: who's born today, and their news ([ADR-0043](docs/adr/0043-read-api-and-page.md)) |

```
Wikidata (QLever) ──IndexSync, daily──▶ ActorTopic (compacted) ──▶ ActorConsumer ──▶ actors, actors_by_birthday ──┐
                                               │                                                                   │
                                               └──▶ name index (in memory) ──┐                                     ├──▶ read-api ──▶ http://localhost:8080/
RSS feeds ──FeedPoller, every 15 min──▶ NewsTopic ──────────────────────▶ NewsMatcher ──▶ news, news_by_actor ─────┘     (page + JSON)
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
**[`docs/adr/`](docs/adr/README.md)** (37 records; the index marks which are in force, proposed, or superseded).

---

## Tech Stack

| Technology | Version | Role |
|---|---|---|
| Java | 21 | Application language (ADR-0029) |
| Apache Kafka | 4.0.2 | Distributed message broker + plain consumer client (ADR-0026, ADR-0029) |
| Apache Cassandra | 3.x | Distributed NoSQL database |
| Cassandra Java Driver | 3.11.5 | Cassandra client — EOL, migration tracked in [ADR-0030](docs/adr/0030-datastax-driver-4-migration.md) |
| org.json | 20250107 | Kafka wire-format codec (`imdb-common`) |
| Jackson | 2.18.11 | `jackson-core` streams the actor-index SPARQL result row by row (`IndexSync`); `jackson-databind` is only a runtime dependency of the Cassandra driver 3.x. Both pinned via the Jackson BOM |
| SLF4J + Logback | 2.0.16 / 1.5.12 | Structured logging |
| Micrometer | 1.17.1 | Metrics in every service, in Prometheus format ([ADR-0045](docs/adr/0045-metrics-and-alerting.md)) |
| Prometheus / Alertmanager / Grafana | 3.15.0 / 0.34.1 / 13.2.3 | Metrics, tested alert rules, a provisioned dashboard; optional Compose profile `monitoring` (ADR-0045) |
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
│       │   ├── contract/{ActorFields,ArticleFields}  # JSON field-name constants
│       │   ├── contract/Topics.java               # Topic names + shared defaults
│       │   ├── metrics/MetricsServer.java         # Micrometer registry + :9404/metrics (ADR-0045)
│       │   └── model/{Actor,Article}.java    # Wire models with toJson()/fromJson()
│       └── test/java/…/*WireFormatTest.java       # Producer → consumer round trips
│
├── kafka-producer/                  # Maven module — data ingestion
│   └── src/main/java/
│       ├── ProducerApplication.java # Entry point — runs FeedPoller and the daily IndexScheduler
│       ├── IndexScheduler.java      # Refreshes the actor index daily at index.syncTimeUtc (ADR-0041)
│       ├── IndexSync.java           # Entry point — actor index from Wikidata via QLever, published as a delta (ADR-0032/0035/0042)
│       ├── index/                   # WikidataActorQuery, SparqlClient, ActorIndexParser, ActorTopicSnapshot, IndexDelta
│       ├── FeedPoller.java          # RSS/Atom feeds → NewsTopic every 15 min (ADR-0033/0036)
│       ├── feed/                    # FeedFetcher (conditional GET), FeedParser (RSS + Atom), SeenArticles
│       └── KafkaProducers.java      # The one producer configuration (idempotent, acks=all)
│
├── stream-processor/                 # Maven module — stream processing
│   └── src/main/java/
│       ├── ActorConsumer.java       # Plain Kafka consumer — ActorTopic → Cassandra
│       ├── NewsMatcher.java         # NewsTopic → match against the actor index → news, news_by_actor
│       ├── consumer/CommitAfterWriteLoop.java # Shared poll → handle → commit loop (retry vs skip)
│       ├── matcher/                 # NameIndex, Tokens, ActorIndexLoader (index from ActorTopic)
│       └── cassandra/
│           ├── SchemaInitializer.java  # Entry point — creates keyspace + tables
│           ├── CassandraConnector.java # Cluster connection (AutoCloseable)
│           ├── KeyspaceCreator.java    # CREATE KEYSPACE
│           ├── TableCreator.java       # CREATE TABLE (+ adds new columns to existing tables)
│           └── BirthdayKey.java        # actors_by_birthday key + stale-row detection
│
├── read-api/                        # Spring Boot app — read-only API and page (ADR-0043)
│   └── src/main/
│       ├── java/readapi/
│       │   ├── ReadApiApplication.java # @SpringBootApplication entry point
│       │   ├── domain/              # Plain Java: no Spring, no Cassandra
│       │   │   ├── model/           # Actor (age rule), NewsLink, Role, Article, BornToday, DeadLetter, ...
│       │   │   ├── port/            # ActorReadStore (one partition per read), DeadLetterReader
│       │   │   └── service/         # BornTodayService, ActorService, DeadLetterService
│       │   ├── infrastructure/
│       │   │   ├── cassandra/       # CassandraActorReadStore (explicit CQL, driver 4.x) + TextValues (text → typed)
│       │   │   ├── config/          # DomainConfig: wires the domain services into Spring
│       │   │   └── kafka/           # KafkaDeadLetterReader: newest DeadLetterTopic records, no consumer group (ADR-0044)
│       │   └── web/                 # ApiController, DeadLetterController (HTTP only), dto/Responses, ApiErrors, headers filter
│       └── resources/
│           ├── application.properties # Port, bind address, spring.cassandra.*, /health
│           └── static/              # index.html ("Born Today") and dead-letters.html
│
├── monitoring/                      # Compose profile `monitoring` (ADR-0045)
│   ├── prometheus/                  # prometheus.yml, alerts.yml + alerts_test.yml (promtool)
│   ├── alertmanager/                # alertmanager.yml (no notifications), alertmanager.discord.yml
│   └── grafana/                     # Provisioned data source + "Pipeline overview" dashboard
│
├── docs/
│   ├── architecture.md              # Global architecture — C4 views, semantics, limitations
│   └── adr/                         # Architecture decision records (0001–0045)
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

- `Actor` (ActorTopic) and `Article` (NewsTopic) carry their own codec. The producers publish
  `toJson()`, and the consumers parse with `fromJson()`, so both sides run the same code and
  a field rename can't silently break one of them (ADR-0031)
- `WireFormatTest` and `ArticleWireFormatTest` round-trip both models and pin the literal
  field names. Changing one would break records already on the topic, so it fails the build
- `AppConfig` loads the running module's own `config.properties` (`imdb-common` ships
  none); any key can be overridden by an environment variable
- Only dependency: `org.json`. Keep it small: any change here rebuilds both deployables

### kafka-producer

Responsible for data ingestion: the actor index from Wikidata, and news from RSS feeds.

**Actor index (`IndexSync`, once at install, then daily at 04:00 UTC inside the producer,
[ADR-0041](docs/adr/0041-daily-index-refresh-in-the-producer.md)):** one SPARQL query to [QLever](https://qlever.dev)
(live Wikidata) returns every person with an actor occupation, an IMDb id, a full birth
date and at least `index.minSitelinks` Wikipedia sitelinks: about 79,000 people, in 6–13 s.
The answer is compared with the index already in the compacted `ActorTopic` (keyed by IMDb
id), and only the difference is published: new or changed actors, plus a tombstone for each
actor who left, which removes them downstream. If more than 5% would leave at once, the
removals are withheld as suspicious ([ADR-0042](docs/adr/0042-delta-index-sync.md)).
A truncated or inconsistent response is rejected as a whole, and nothing is published.
`--full` republishes everyone; `--dry-run` fetches and parses without Kafka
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


---

### stream-processor

Responsible for consuming Kafka events, transforming them, and persisting to Cassandra.

Both consumers run through `CommitAfterWriteLoop`. An offset is committed only after its write
succeeds. A Cassandra failure rewinds and pauses the partition, then retries with backoff.
A record that can never be processed (malformed JSON, say) is first published to
`DeadLetterTopic` with where it came from and why, then skipped. `DeadLetterReplayer` sends
such records back once the cause is fixed
([ADR-0044](docs/adr/0044-dead-letter-topic.md)).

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
- Labels each actor link `subject` (named in the headline) or `mentioned` (named only in the
  summary). When two matched actors share a name, only the one with more Wikipedia pages is
  stored ([ADR-0039](docs/adr/0039-free-rule-based-role-classifier.md)).

On 36 real articles these rules raised precision on "this article is about the actor" from
60% to 81%, at no cost (measured with the `eval` module). Known gaps: a subject named only
in the summary is labelled `mentioned`, a namesake is caught only if both people are indexed,
and headlines using a spelling other than the index label are missed. For how this compares
with the paid Claude alternative, see
[docs/news-role-comparison.md](docs/news-role-comparison.md).

**SchemaInitializer** — one-off setup:
```
KeyspaceCreator → TableCreator
```

### read-api

A read-only HTTP API and one page over the serving tables
([ADR-0043](docs/adr/0043-read-api-and-page.md)). It's a **Spring Boot 4.1** application:
Spring MVC on virtual threads, the `CqlSession` (Cassandra driver 4.x) that Spring Boot
configures, and Actuator for `/health`. It inherits from Spring Boot's parent, not the root
POM, so Spring manages its versions. Every endpoint is a single-partition or point read.
Configuration is in `application.properties`, overridable Spring-style
(`SERVER_PORT`, `SPRING_CASSANDRA_CONTACTPOINTS`, …).

| Endpoint | Returns |
|---|---|
| `GET /` | The **Born Today** page: actors born on a day, most notable first, with their latest news (subjects first) |
| `GET /api/born-today?date=MM-DD&inNews=true&limit=50&newsPerActor=3` | The same as JSON; `date` defaults to today (UTC) |
| `GET /api/actors/{id}` | One actor, typed: dates, age, sitelinks, Wikidata/TMDB ids |
| `GET /api/actors/{id}/news?role=subject&limit=20&before=…` | An actor's news, newest first; `next` gives the next page's `before` |
| `GET /api/news/{id}` | One article |
| `GET /dead-letters.html`, `GET /api/dead-letters?topic=NewsTopic&limit=50` | Records the pipeline could never process, newest first: source, error, the original record, and the replay commands ([ADR-0044](docs/adr/0044-dead-letter-topic.md)). "Born Today" links to it, with the count in red when it isn't zero |
| `GET /health` | Actuator health with a Cassandra check: `200` UP, `503` DOWN |
| `GET :8081/prometheus` | Metrics for Prometheus, on the management port, which Compose doesn't publish ([ADR-0045](docs/adr/0045-metrics-and-alerting.md)) |

- **Typed once, here:** text columns become dates and numbers, and a value that doesn't
  parse is `null`, never an error.
- **Errors are JSON:** `400` for bad input, `404` for something missing, `405` for anything
  but `GET`.
- **No authentication:** Compose publishes it on `127.0.0.1:8080` only. Don't expose it as is.

To preview the page **without Docker or Cassandra**, on sample data:

```bash
mvn -q install -DskipTests
mvn -q -f read-api/pom.xml exec:java -Dexec.classpathScope=test -Dexec.mainClass=readapi.DevServer
# then open http://localhost:8080/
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
| `wikidataId` | text | Wikidata item, e.g. `Q132616` |
| `deathDate` | text | ISO date, if deceased |
| `sitelinks` | text | Wikipedia sitelink count, the notability measure |
| `tmdbId` | text | TMDB person id, kept for later enrichment |

Each record writes only the fields it carries, so a missing optional field never erases a
stored value.

#### `actors_by_birthday`
| Column | Type | Description |
|---|---|---|
| `monthDay` (partition key) | text | `MM-DD` |
| `sitelinks` (clustering, DESC) | int | Notability; an `int` so it sorts numerically |
| `idActor` (clustering) | text | IMDb actor ID |
| `name`, `birthDate`, `deathDate` | text | Denormalised for the birthday view |

`SELECT * FROM actors_by_birthday WHERE monthDay = '09-28'` gives today's actors, most
notable first, from one partition ([ADR-0032](docs/adr/0032-wikidata-actor-index.md)).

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
| `role` | text | `subject` or `mentioned` ([ADR-0039](docs/adr/0039-free-rule-based-role-classifier.md)); null on rows written before it |

`SELECT * FROM news_by_actor WHERE idActor = 'nm0004266' LIMIT 10` gives an actor's latest
articles from one partition.

**No longer created or written:** `newsTable` (imdb8 news with word-frequency tags), and
`movies`, `topRatedMovies` and `actorMovies`, whose only source was the imdb8 CSV seed tier
([ADR-0037](docs/adr/0037-remove-imdb8-and-csv-seed-tier.md)). On an existing install the
tables and their data are left in place, not dropped.

---

## Kafka Topics

| Topic | Producer | Consumer | Message format | Key |
|---|---|---|---|---|
| `ActorTopic` (compacted) | `IndexSync` | `ActorConsumer`; `NewsMatcher` (index loader) | JSON (Actor) | IMDb id |
| `NewsTopic` | `FeedPoller` | `NewsMatcher` | JSON (Article) | SHA-256 of the link |
| `DeadLetterTopic` (30-day retention) | `ActorConsumer`, `NewsMatcher` (records they can never process) | `DeadLetterReplayer` (on demand) | JSON envelope: original record verbatim + error ([ADR-0044](docs/adr/0044-dead-letter-topic.md)) | the original key |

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

Both modules read `src/main/resources/config.properties` (packed into the jar). Any key can
be overridden by an environment variable named after it: `kafka.broker` → `KAFKA_BROKER`,
`news.pollMinutes` → `NEWS_POLLMINUTES`. **No API key or secret is needed anywhere**; every
source is public.

### kafka-producer — `config.properties`

```properties
kafka.broker=localhost:9092
kafka.topic.actor=ActorTopic
kafka.topic.news=NewsTopic

# Actor index (ADR-0032, ADR-0035): IndexSync queries Wikidata through QLever
index.endpoint=https://qlever.dev/api/wikidata
index.minSitelinks=5
index.timeoutSeconds=120

# News (ADR-0033, ADR-0036): FeedPoller polls these feeds (comma-separated) every news.pollMinutes
news.feeds=https://variety.com/feed/,https://deadline.com/feed/,https://www.hollywoodreporter.com/feed/,https://www.indiewire.com/feed/,https://collider.com/feed/,https://screenrant.com/feed/,https://www.etonline.com/news/rss
news.pollMinutes=15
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
# Used by every statement (schema creation and both consumers)
cassandra.keyspace=imdb_keyspace2
```

---

## Setup & Run

### Option A: Docker Compose

Needs Docker with **about 3 GB of memory available to it** (Kafka and Cassandra are both
JVMs), and outbound HTTPS. The `End-to-end` GitHub Actions workflow runs exactly this stack
and checks its output ([ADR-0040](docs/adr/0040-end-to-end-checks-in-github-actions.md)).

```bash
docker compose up -d --build        # everything: Kafka (KRaft), topics, Cassandra schema,
                                    # first actor index, producer, actor consumer, news matcher,
                                    # read API — then open http://localhost:8080/
docker compose run --rm index-sync  # refresh the actor index now (the producer also does it daily)
docker compose run --rm index-sync IndexSync --full  # republish every actor (e.g. after wiping Cassandra)
docker compose run --rm actor-consumer DeadLetterReplayer --dry-run   # list dead letters (also at http://localhost:8080/dead-letters.html); drop --dry-run to replay
docker compose logs -f news-matcher
docker compose down -v              # stop and delete all data
```

Kafka is on `localhost:9092` and Cassandra on `localhost:9042`, so modules can also be run
from the IDE against this stack.

**Monitoring** is optional, in the Compose profile `monitoring`
([ADR-0045](docs/adr/0045-metrics-and-alerting.md)). It adds about 400 MB:

```bash
docker compose --profile monitoring up -d --build
# Grafana        http://localhost:3000  (admin / admin, or GRAFANA_ADMIN_PASSWORD): "Pipeline overview"
# Prometheus     http://localhost:9090  (Alerts tab: the 9 rules and what's firing)
# Alertmanager   http://localhost:9093
```

Each service serves its metrics at `:9404/metrics`. The alert rules are in
`monitoring/prometheus/alerts.yml`, with unit tests in `alerts_test.yml`. By default,
Alertmanager notifies nobody.

**Alerts on Discord.** Each alert posts what's wrong and what to do, and a second message
when it's resolved:

```bash
# 1. Discord: channel > Edit channel > Integrations > Webhooks > New Webhook > Copy Webhook URL
mkdir -p monitoring/alertmanager/secrets      # gitignored: the URL lets anyone post to the channel
printf '%s' '<webhook URL>' > monitoring/alertmanager/secrets/discord_webhook_url
echo 'ALERTMANAGER_CONFIG=alertmanager.discord.yml' >> .env    # .env is gitignored too
docker compose --profile monitoring up -d alertmanager
# 2. Test: post a fake alert; it appears in the channel within about 30 s
curl -XPOST localhost:9093/api/v2/alerts -H 'Content-Type: application/json' \
  -d '[{"labels":{"alertname":"DiscordTest","severity":"warning"},"annotations":{"summary":"Test alert","action":"Nothing to do"}}]'
```

**Discord from CI, without a server:** add the webhook URL as the repository secret
`DISCORD_WEBHOOK_URL` (Settings → Secrets and variables → Actions). Every end-to-end run
then sends its alerts to that channel, including the `DeadLetterRecorded` that stage 9's
malformed record always raises, and stage 10 fails if Alertmanager can't deliver to
Discord. Without the secret, the run skips that check.

For Telegram or email, uncomment a receiver in `monitoring/alertmanager/alertmanager.yml`
and put its secret in `monitoring/alertmanager/secrets/`.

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

GitHub Actions runs the same build on every pull request (`CI`). It also runs the whole
Compose stack and checks what reaches Cassandra (`End-to-end`) on pull requests that
change code, and weekly ([ADR-0040](docs/adr/0040-end-to-end-checks-in-github-actions.md)).

#### 3. Initialize the Cassandra schema

```bash
cd stream-processor
mvn compile exec:java -Dexec.mainClass="cassandra.SchemaInitializer"
```

#### 4. Run

Run each entry point with Maven from its module's directory (`mvn exec:java` runs the module
in the current directory).

```bash
# Consumers first (each in its own terminal)
cd stream-processor && mvn exec:java -Dexec.mainClass="ActorConsumer"
cd stream-processor && mvn exec:java -Dexec.mainClass="NewsMatcher"   # waits until the actor index is loaded

# The actor index: once (the producer below then refreshes it daily)
cd kafka-producer && mvn exec:java -Dexec.mainClass="IndexSync"

# The producer: feed poller every 15 min + daily index refresh, continuously
cd kafka-producer && mvn exec:java -Dexec.mainClass="ProducerApplication"
```

Checks that need neither Kafka nor Cassandra:

```bash
cd kafka-producer
mvn exec:java -Dexec.mainClass="IndexSync"  -Dexec.args="--dry-run"          # fetch + parse the index
mvn exec:java -Dexec.mainClass="FeedPoller" -Dexec.args="--once --dry-run"   # poll the feeds once
```

---

## Known Limitations

The most important ones, stated plainly. Full list with analysis in
[`docs/architecture.md §12`](docs/architecture.md#12-known-limitations).

**Resolved:** consumer restarts no longer lose data, Spark and the old Kafka client are
gone, failed writes are retried instead of skipped, there is now a "news by actor" query
(`news_by_actor`), and the unofficial, key-metered imdb8 provider is gone entirely.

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
5. **Alerts notify nobody until you configure a channel.** Dead letters, failing Cassandra
   writes, consumer lag, a failed index refresh and silent feeds all raise tested alerts
   ([ADR-0045](docs/adr/0045-metrics-and-alerting.md)), but only with the `monitoring`
   profile running. Alertmanager has no receiver by default, so until one is set up, alerts
   are only visible in its UI and in Grafana.
6. **Kafka and Cassandra themselves aren't measured.** Their problems show up from the
   pipeline's side (failing writes, lag, a service down), but there are no broker, disk
   or compaction metrics.
7. **No movie data.** Movie metadata, the top-250 ranking and filmographies came only from
   the imdb8 CSV seed tier, which is removed. Bringing them back needs a source, such as TMDB
   credits (via `tmdbId`) or IMDb's public `title.*` datasets
   ([ADR-0037](docs/adr/0037-remove-imdb8-and-csv-seed-tier.md)).

---

## Documentation

| Document | Contents |
|---|---|
| [`docs/architecture.md`](docs/architecture.md) | Why the architecture exists, C4 views, runtime sequences, data architecture, delivery semantics, failure modes, scaling model, quality attributes, known limitations, target architecture |
| [`docs/adr/`](docs/adr/README.md) | 45 architecture decision records |

### Already implemented

| Change | ADR |
|---|---|
| Drop Spark → plain Kafka consumers (fixes the restart gap as a side effect) | [0026](docs/adr/0026-replace-spark-with-plain-kafka-consumers.md) |
| Java 21 + dependency refresh (Kafka client, Jackson, SLF4J, Logback, OpenCSV, org.json) | [0029](docs/adr/0029-java-21-and-dependency-refresh.md) |
| Parent POM + shared `imdb-common` module: one wire-format codec, one `AppConfig`, one build command | [0024](docs/adr/0024-parent-pom-and-shared-module.md), as amended by [0031](docs/adr/0031-shared-module-owns-wire-codec.md) |
| Docker Compose: the whole pipeline in one command (**not yet run end-to-end**) | [0021](docs/adr/0021-docker-compose-local-environment.md), as amended by [0034](docs/adr/0034-docker-compose-kraft-java21.md) |
| Actor index and birthdays from Wikidata via QLever: compacted `ActorTopic`, `actors_by_birthday` | [0032](docs/adr/0032-wikidata-actor-index.md), as amended by [0035](docs/adr/0035-qlever-for-the-actor-index.md) and [0036](docs/adr/0036-feedpoller-and-newsmatcher.md) (`mul` labels) |
| News-first: RSS `FeedPoller` → `NewsTopic` → `NewsMatcher` → `news`, `news_by_actor`; `NewsProducer`, `NewsConsumer` and the tags removed | [0033](docs/adr/0033-news-first-rss-ingestion.md), as implemented by [0036](docs/adr/0036-feedpoller-and-newsmatcher.md) |
| Remove the imdb8 provider and the CSV seed tier: no API key or unofficial provider left; `movies` / `topRatedMovies` / `actorMovies` no longer created | [0037](docs/adr/0037-remove-imdb8-and-csv-seed-tier.md) |

### Planned work

The v2 redesign ([`docs/architecture.md §14`](docs/architecture.md#14-the-v2-redesign-proposed-full-rewrite),
revised in [§14.6](docs/architecture.md#146-revision-after-the-data-source-spike-proposed-2026-09-28))
is now built: news-first, with the actor index from Wikidata, news from RSS feeds, and
matching done locally. It replaced the earlier TMDB + per-actor news search + LLM plan
([0027](docs/adr/0027-tmdb-as-sole-data-provider.md), [0028](docs/adr/0028-general-news-api-with-inline-relevance-agent.md)).

| Order | Change | ADR |
|---|---|---|
| ✅ | Run the stack end-to-end, in GitHub Actions | [0040](docs/adr/0040-end-to-end-checks-in-github-actions.md) |
| ✅ | Schedule `IndexSync` daily, inside the producer | [0041](docs/adr/0041-daily-index-refresh-in-the-producer.md) |
| — | Migrate to the DataStax Java Driver 4.x — not urgent, tracked so it isn't forgotten | [0030](docs/adr/0030-datastax-driver-4-migration.md) |
| deferred | LLM relevance call inside `NewsMatcher`, only if measured precision is poor | [0028](docs/adr/0028-general-news-api-with-inline-relevance-agent.md) |
| ✅ | Dead-letter topic and replay (implements 0020 with changes) | [0044](docs/adr/0044-dead-letter-topic.md) |
| deferred | Prometheus + Grafana | [0023](docs/adr/0023-observability-stack.md) |
| ✅ | Read API and page, on Spring Boot (implements 0022 with changes) | [0043](docs/adr/0043-read-api-and-page.md) |

**Superseded by the above:** [0018](docs/adr/0018-migrate-to-structured-streaming.md) (Structured
Streaming — no longer pursued now that Spark is being dropped, not upgraded) and
[0025](docs/adr/0025-llm-news-enrichment-agent.md) (the async, cache-gated agent — right-sized
down to the inline version). [0019](docs/adr/0019-avro-and-schema-registry.md) (Avro + Schema
Registry) stays proposed but lower priority, since the shared-module route above gets most of its
safety value for far less cost.

Also outstanding, not warranting an ADR: unit tests, and renaming the repository to
`imdb-streaming-pipeline`.
