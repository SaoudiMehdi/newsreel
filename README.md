# Newsreel

[![CI](https://github.com/SaoudiMehdi/newsreel/actions/workflows/ci.yml/badge.svg?branch=develop)](https://github.com/SaoudiMehdi/newsreel/actions/workflows/ci.yml)
[![End-to-end](https://github.com/SaoudiMehdi/newsreel/actions/workflows/e2e.yml/badge.svg?branch=develop)](https://github.com/SaoudiMehdi/newsreel/actions/workflows/e2e.yml)

A streaming pipeline that answers two questions: **which notable actors were born today,
and what is the news about them?**

- It builds an index of ~83,000 actors from **Wikidata** and collects entertainment news
  continuously from public **RSS feeds**.
- Both flow through **Kafka**. Plain Kafka consumers match each article to the actors it
  names, and **Cassandra** serves the results.
- A **Spring Boot** API and page read them back, and **Prometheus** alerts when something
  breaks.

No API key or paid service is needed.

```
Wikidata (QLever) ─IndexSync, daily─▶ ActorTopic (compacted) ─▶ ActorConsumer ─▶ actors, actors_by_birthday ─┐
                                            │                                                                │
                                            └─▶ name index (in memory) ─┐                                    ├─▶ read-api ─▶ page + JSON
RSS feeds ─FeedPoller, every 15 min─▶ NewsTopic ──────────────────▶ NewsMatcher ─▶ news (+ by actor, by day) ─┘
                                                                         │
                                                  unprocessable records ─┴─▶ DeadLetterTopic ─▶ alert, replay
```

## Contents

- [Quick start](#quick-start)
- [Design in brief](#design-in-brief)
- [Modules](#modules)
- [Read API](#read-api)
- [Data model](#data-model)
- [Operations](#operations)
- [Configuration](#configuration)
- [Development](#development)
- [Limitations](#limitations)
- [Documentation](#documentation)
- [License](#license)

## Quick start

You need Docker with about **3 GB of memory** and outbound HTTPS.

```bash
docker compose up -d --build
```

This one command creates the Kafka topics and the Cassandra schema, builds the first actor
index (about 1 minute), then starts the producer, both consumers and the read API.
Loading the 83,000 actors into Cassandra takes about 10 minutes; news arrives with the
next feed poll.

Then open **http://localhost:8080/** to see the **Born Today** page.

| Command | Purpose |
|---|---|
| `docker compose logs -f news-matcher` | Follow a service |
| `docker compose run --rm index-sync` | Refresh the actor index now (the producer also does it daily at 04:00 UTC) |
| `docker compose run --rm index-sync IndexSync --full` | Republish every actor, e.g. after wiping Cassandra |
| `docker compose --profile monitoring up -d` | Add Prometheus, Alertmanager and Grafana ([Operations](#operations)) |
| `docker compose run --rm cassandra-backup now` | Back up the news tables now (also done daily, [Backups](#backups)) |
| `docker compose down -v` | Stop and delete all data (backups in `./backups` are kept) |

## Design in brief

- **Cost scales with sources, not actors.** The index is one SPARQL query a day, and news
  is one conditional GET per feed per poll. Actors are matched locally, so tracking 83,000
  actors costs the same as tracking 6 ([ADR-0033](docs/adr/0033-news-first-rss-ingestion.md)).
- **Kafka is the system of record.** The compacted `ActorTopic` *is* the actor index, and
  Cassandra can be rebuilt from it. A downstream failure costs a replay, never a re-fetch.
- **At-least-once delivery, made safe by idempotent writes.** Offsets are committed only
  after the Cassandra write. Every write is an upsert on a stable key, so a replay
  converges to the same rows ([ADR-0009](docs/adr/0009-at-least-once-with-idempotent-upserts.md)). An
  article keeps the time it was first stored under, so a re-published copy converges too
  ([ADR-0056](docs/adr/0056-stable-article-time-and-tie-safe-paging.md)).
- **No record is silently lost.**
  - A Cassandra failure pauses and retries the partition.
  - A record that can never be processed goes to `DeadLetterTopic` with its error, raises
    an alert, and can be replayed ([ADR-0044](docs/adr/0044-dead-letter-topic.md)).
- **Kappa, not Lambda.** There is one streaming path, and no batch layer recomputing the
  same views ([ADR-0002](docs/adr/0002-kappa-architecture.md)).

The full architecture (C4 views, runtime sequences, delivery semantics, failure modes and
scaling) is in **[`docs/architecture.md`](docs/architecture.md)**. Every decision is recorded
in **[`docs/adr/`](docs/adr/README.md)**.

## Modules

| Module | Runs as | Responsibility |
|---|---|---|
| `newsreel-common` | library | The Kafka wire contract (`Actor`, `Article` and their JSON codec, pinned by golden tests), `AppConfig`, `MetricsServer` |
| `kafka-producer` | `index-sync` (one-shot), `producer` | `IndexSync` publishes the actor index as a **delta** against `ActorTopic`: changed actors, plus tombstones for actors who left. `FeedPoller` publishes new feed articles every 15 minutes. `IndexScheduler` re-runs `IndexSync` daily |
| `stream-processor` | `schema-init` (one-shot), `actor-consumer`, `news-matcher` | `ActorConsumer` writes actors and birthdays. `NewsMatcher` matches articles against an in-memory name index and labels each link `subject` or `mentioned`. `DeadLetterReplayer` re-sends dead letters |
| `read-api` | `read-api` | Spring Boot 4.1: the page, a JSON API, the dead letters page, health and metrics |
| `eval` | never deployed | Offline measurement of matching precision ([`eval/README.md`](eval/README.md)) |

**How matching works.** Each run of 2–6 consecutive words in an article's title and summary
is looked up in a name index, so the cost grows with the article, not with the number of
actors. Matching is case-sensitive and whole-word, and single-word names are skipped.

**Labels.** An actor named in the headline is labelled `subject`; one named only in the
summary is `mentioned`. When two matched actors share a name, only the better-known one is
kept. On 36 real articles (55 actor links) labelled by Claude Opus under a written policy,
these rules raised precision on "this article is about the actor" from 60% to 81%, give or
take about 13 points on a set this small. The labels and article links are in
[`eval/data`](eval/data); the articles' text isn't redistributed
([ADR-0039](docs/adr/0039-free-rule-based-role-classifier.md),
[comparison with an LLM-based alternative](docs/news-role-comparison.md)).

## Read API

**Pages**, each with a search box for actors in the header:

| Page | Shows |
|---|---|
| `/` | **Born Today**: actors born on a day, most notable first, with their latest news |
| `/news` | **Latest news**: every matched article, newest first, with the actors it names, and who is trending this week ([ADR-0051](docs/adr/0051-latest-news-feed-and-trending.md)) |
| `/week` | **Birthdays this week**: seven days, the most notable actors of each day |
| `/on-this-day` | **On this day**: actors who died on a day, most notable first, with their age at death and how many years ago; round anniversaries are marked ([ADR-0052](docs/adr/0052-on-this-day-from-the-search-index.md)) |
| `/actors/{id}` | **An actor**: profile, links to Wikidata, IMDb and TMDB, and their full news timeline (about them, or mentions) |
| `/about` | What Newsreel is and how it works, with live figures |
| `/privacy` | No accounts, no cookies, no tracking |

**API** (JSON):

| Endpoint | Returns |
|---|---|
| `GET /api/born-today?date=MM-DD&inNews=true&limit=50&newsPerActor=3` | Born Today. `date` defaults to today (UTC) |
| `GET /api/birthdays?from=MM-DD&days=7&perDay=8` | Consecutive days of birthdays, most notable first, without news |
| `GET /api/on-this-day?date=MM-DD&limit=50` | Actors who died on a day, most notable first, with `ageAtDeath` and `yearsAgo`. `date` defaults to today (UTC) |
| `GET /api/news?before=…&limit=20` | The latest news across all actors, newest first, each with its actors (id, current name, role); `next` is the following page's `before`: the last article's time and id, so articles sharing a second are never skipped ([ADR-0056](docs/adr/0056-stable-article-time-and-tie-safe-paging.md)) |
| `GET /api/trending?days=7&limit=10` | The actors trending over the last days: articles about them count double, newer ones more, and an actor's usual amount of news less ([ADR-0055](docs/adr/0055-trending-favours-recent-and-unusual-news.md)) |
| `GET /api/search?q=anne+hath&limit=8` | Actors by name: each word starts a word of the name, in any order, ignoring case and accents; most notable first ([ADR-0050](docs/adr/0050-actor-search-and-ui-release-1.md)). With no exact match, close spellings, marked `approximate` ([ADR-0054](docs/adr/0054-typo-tolerant-search.md)) |
| `GET /api/actors/{id}` | One actor by Wikidata id (e.g. `Q36301`), typed: dates, age, sitelinks, and IMDb and TMDB ids when known |
| `GET /api/actors/{id}/news?role=subject&limit=20&before=…` | An actor's news, newest first. `next` is the following page's `before`, as for `/api/news` |
| `GET /api/news/{id}` | One article |
| `GET /api/status` | The search index's size and age, and today's date |
| `GET /dead-letters.html`, `GET /api/dead-letters?topic=&limit=` | Records the pipeline couldn't process: origin, error, payload, and how to replay them |
| `GET /health` | `200` when up, `503` when Cassandra is unreachable |
| `GET :8081/prometheus` | Metrics, on a management port that Compose doesn't publish |

Every endpoint is one single-partition read (or a few), except search, which is answered
from an in-memory index of all names, rebuilt from Cassandra every 15 minutes. Errors are
JSON: `400`, `404`, or `405` for anything but `GET`. There is **no authentication**:
Compose binds the API to `127.0.0.1:8080`, and it shouldn't be exposed as is.

## Data model

Keyspace `newsreel`. Each table is designed for one query
([ADR-0008](docs/adr/0008-cassandra-query-first-data-model.md)):

| Table | Primary key | Serves |
|---|---|---|
| `actors` | `(idActor)` | An actor's profile |
| `actors_by_birthday` | `((monthDay), sitelinks DESC, idActor)` | Actors born on a day, most notable first |
| `news` | `(id)`, the SHA-256 of the link | An article. Only articles that matched at least one actor are stored |
| `news_by_actor` | `((idActor), publishedAt DESC, newsId)` | An actor's latest news, each with its `role` |
| `news_by_day` | `((day), publishedAt DESC, newsId)` | The latest news across all actors, one partition per UTC day, with the actors each article names ([ADR-0051](docs/adr/0051-latest-news-feed-and-trending.md)) |

| Kafka topic | Key | Producer → consumers |
|---|---|---|
| `ActorTopic`, compacted | Wikidata id (`Q…`); a null value removes the actor | `IndexSync` → `ActorConsumer`, `NewsMatcher` (index) |
| `NewsTopic` | SHA-256 of the article link | `FeedPoller` → `NewsMatcher` |
| `DeadLetterTopic`, 30-day retention | The original key | Both consumers → `DeadLetterReplayer`, read API |

Topics have 3 partitions. Payloads are JSON; the field names are fixed by `newsreel-common`'s
golden tests.

## Operations

### Monitoring and alerts

```bash
echo "GRAFANA_ADMIN_PASSWORD=$(openssl rand -hex 16)" >> .env   # required: Grafana has no default
docker compose --profile monitoring up -d     # adds about 400 MB
```

| UI | Address |
|---|---|
| Grafana, "Pipeline overview" dashboard | http://localhost:3000 (`admin` / your `GRAFANA_ADMIN_PASSWORD`) |
| Prometheus: targets and alert rules | http://localhost:9090 |
| Alertmanager | http://localhost:9093 |

Each pipeline service, and the backup service, serves its metrics at `:9404/metrics`. There
are 11 alert rules, in
[`monitoring/prometheus/alerts.yml`](monitoring/prometheus/alerts.yml). Each comes with
`promtool` unit tests and says what to do when it fires. They cover:
- a service down;
- a dead letter;
- Cassandra writes failing;
- consumer lag;
- a failed or stale index refresh;
- failing or silent feeds;
- read API errors;
- a failed news backup, or none for 26 hours ([ADR-0053](docs/adr/0053-backup-metrics-and-alerts.md)).

([ADR-0045](docs/adr/0045-metrics-and-alerting.md))

### Alerts on Discord

By default, alerts are only visible in the UIs. To post them to a Discord channel, run this
on the machine that runs the stack:

```bash
# Discord: channel > Edit channel > Integrations > Webhooks > New Webhook > Copy Webhook URL
mkdir -p monitoring/alertmanager/secrets          # gitignored
printf '%s' '<webhook URL>' > monitoring/alertmanager/secrets/discord_webhook_url
echo 'ALERTMANAGER_CONFIG=alertmanager.discord.yml' >> .env    # gitignored
docker compose --profile monitoring up -d alertmanager
```

Anyone with the webhook URL can post to the channel, so never commit it. Each alert posts
what's wrong and what to do, then a second message when it's resolved.

In CI, the repository secret `DISCORD_WEBHOOK_URL` makes every end-to-end run deliver a
real alert, and the run checks that it got through. For Telegram or email, see the
receivers commented out in
[`alertmanager.yml`](monitoring/alertmanager/alertmanager.yml).

### Dead letters

A record a consumer can never process is published to `DeadLetterTopic` before its offset
is committed. It's shown at http://localhost:8080/dead-letters.html. Once the cause is
fixed, re-send it:

```bash
docker compose run --rm actor-consumer DeadLetterReplayer --dry-run      # list them
docker compose run --rm actor-consumer DeadLetterReplayer --topic NewsTopic --since 2026-10-01T00:00:00Z
```

### Backups

The news history is the only data that can't be fetched again: feeds only show their
latest items. The `cassandra-backup` service exports `news`, `news_by_actor` and `news_by_day` every day
at 03:00 UTC into `./backups/newsreel-<time>.tar.gz` (CSV inside), and keeps 14 days
([ADR-0049](docs/adr/0049-daily-news-backup.md)). Every end-to-end run empties the tables
and restores them from a fresh backup, so restoring is known to work. A failed backup fires
`BackupFailed`, and no good backup for 26 hours fires `BackupStale`; each run also checks
that a backup with Cassandra unreachable fails, leaves no archive, and fires the alert
([ADR-0053](docs/adr/0053-backup-metrics-and-alerts.md)).
The Grafana dashboard's "News backup" row shows the last result, the time since the last
good backup, the newest archive's size and the archives kept.

```bash
docker compose run --rm cassandra-backup now                                         # back up now
docker compose run --rm cassandra-backup restore /backups/newsreel-<time>.tar.gz     # restore one
```

`BACKUP_DIR`, `BACKUP_TIMEUTC` and `BACKUP_KEEP_DAYS` change the place, time and retention.
**The backups stay on the same disk until you copy them elsewhere**, e.g. a nightly
`rclone` of `./backups` to object storage.

Actors don't need a backup: `docker compose run --rm index-sync IndexSync --full` rebuilds
them from Wikidata.

### Health and resources

Every long-running service has a health check (`docker compose ps` shows `healthy`) and a
memory cap (`mem_limit`), so one service can't starve the others. The application JVMs
use a 256 MB heap within a 512 MB cap. Logs are rotated at 3 × 10 MB per service.

## Configuration

The pipeline modules read `config.properties` from their jar, and the read API reads
`application.properties`. **Any key can be overridden by an environment variable** named
after it, e.g. `kafka.broker` becomes `KAFKA_BROKER`. The read API follows Spring's own
rules, e.g. `SPRING_CASSANDRA_CONTACTPOINTS`.

| Key | Default | Purpose |
|---|---|---|
| `kafka.broker` | `localhost:9092` | Kafka bootstrap servers |
| `cassandra.host`, `cassandra.port`, `cassandra.keyspace` | `localhost`, `9042`, `newsreel` | Cassandra |
| `cassandra.datacenter`, `cassandra.requestTimeoutSeconds` | `datacenter1`, `12` | Local datacenter (required by driver 4.x) and per-request timeout |
| `index.minSitelinks` | `5` | Notability threshold: the minimum number of Wikipedia sitelinks to be indexed |
| `index.syncTimeUtc` | `04:00` | Daily refresh time; `index.schedule=false` turns the refresh off |
| `index.maxRemovalPercent` | `5` | A refresh that would remove more of the index than this withholds the removals |
| `news.feeds`, `news.pollMinutes` | 7 feeds, `15` | Feeds polled, and how often |
| `matcher.minIndexNames` | `10000` | `NewsMatcher` waits until its index holds this many names |
| `metrics.port` | `9404` | Metrics endpoint of each pipeline service |
| `search.refresh-interval` (`SEARCH_REFRESHINTERVAL`) | `PT15M` | How often the read API rebuilds its search index from Cassandra |

The full files are
[`kafka-producer/…/config.properties`](kafka-producer/src/main/resources/config.properties),
[`stream-processor/…/config.properties`](stream-processor/src/main/resources/config.properties)
and [`read-api/…/application.properties`](read-api/src/main/resources/application.properties).

## Development

You need Java 21 and Maven 3.9. Build and run all unit tests with:

```bash
mvn clean install
```

These need neither Docker nor Kafka:

```bash
# The read API and its pages on sample data, at http://localhost:8080/. The pages are served
# straight from read-api/src/main/resources/static/: edit them (e.g. in VS Code) and refresh.
mvn -q -f read-api/pom.xml exec:java -Dexec.classpathScope=test -Dexec.mainClass=readapi.DevServer
# Fetch and parse the actor index, or poll the feeds once, without publishing
mvn -q -f kafka-producer/pom.xml exec:java -Dexec.mainClass=IndexSync  -Dexec.args="--dry-run"
mvn -q -f kafka-producer/pom.xml exec:java -Dexec.mainClass=FeedPoller -Dexec.args="--once --dry-run"
```

To run a module from the IDE, run it against the Compose stack, which publishes Kafka on
`localhost:9092` and Cassandra on `localhost:9042`.

**CI** ([`.github/workflows`](.github/workflows)) has two workflows:
- `CI` runs the build and tests, and the `promtool` and `amtool` checks.
- `End-to-end` starts the whole Compose stack on code changes and every Monday. It then
  checks 12 stages, from the index in Cassandra to the dead-letter alert reaching
  Alertmanager ([ADR-0040](docs/adr/0040-end-to-end-checks-in-github-actions.md)).

Changes go through pull requests to `develop`, as [Conventional Commits](https://www.conventionalcommits.org/),
and every commit must build. Decisions that are expensive to reverse get an ADR; existing
ADRs are never edited, only superseded.

## Limitations

- **Matching is name-based.** These are missed:
  - subjects named only in an article's summary;
  - other spellings and single-word names;
  - namesakes whose better-known counterpart isn't indexed.
- **The index favours "notable people who acted".** It's ranked by Wikipedia sitelinks, so
  a politician who once acted outranks most actors. It depends on QLever, a research
  service with no uptime guarantee and no fallback
  ([ADR-0035](docs/adr/0035-qlever-for-the-actor-index.md)).
- **Single node, development-grade.**
  - Kafka has one broker and Cassandra uses `SimpleStrategy` RF=1. Losing the disk loses
    everything but the daily news backups, and those only if they were copied off the host.
  - Kafka and Cassandra have no authentication. Compose binds every published port to
    `127.0.0.1`, so nothing is reachable from the network, and no port may ever be bound
    publicly.
  - Serving the read API publicly needs a TLS reverse proxy in front of it.
- **Kafka and Cassandra aren't measured.** Their problems show up from the pipeline's side
  (failing writes, lag, a service down), but there are no broker, disk or compaction
  metrics.
- **No movie data.** There's no filmography or rating source
  ([ADR-0037](docs/adr/0037-remove-imdb8-and-csv-seed-tier.md)).

## Documentation

| Document | Contents |
|---|---|
| [`docs/architecture.md`](docs/architecture.md) | Context, containers, components, runtime sequences, data model, delivery semantics, failure modes, scaling, quality attributes |
| [`docs/adr/`](docs/adr/README.md) | Architecture decision records: what was decided, why, and what was rejected. The index shows which are in force |
| [`docs/news-role-comparison.md`](docs/news-role-comparison.md) | Rule-based vs LLM-based relevance labelling, measured on the same articles |
| [`eval/README.md`](eval/README.md) | How matching precision is measured |
| [`SECURITY.md`](SECURITY.md) | How to report a vulnerability, and the security model |

## License

[MIT](LICENSE). The actor data comes from [Wikidata](https://www.wikidata.org/) (CC0); news
headlines and links belong to their publishers.
