# Newsreel

[![CI](https://github.com/SaoudiMehdi/newsreel/actions/workflows/ci.yml/badge.svg?branch=develop)](https://github.com/SaoudiMehdi/newsreel/actions/workflows/ci.yml)
[![End-to-end](https://github.com/SaoudiMehdi/newsreel/actions/workflows/e2e.yml/badge.svg?branch=develop)](https://github.com/SaoudiMehdi/newsreel/actions/workflows/e2e.yml)

**Entertainment news, linked to the actors it's about.** Newsreel follows ~74,000 notable
actors and the news that names them: who was born today, what's new about them, who is
trending this week, and who died on this day.

- An index of actors is built daily from **Wikidata**, and news is collected continuously
  from public **RSS feeds**.
- Both flow through **Kafka**. Plain Kafka consumers match each article to the actors it
  names, and **Cassandra** stores the results.
- A **Spring Boot** website and JSON API read them back, and **Prometheus** alerts when
  something breaks.

No API key or paid service is needed.

```
Wikidata (QLever) ─IndexSync, daily─▶ ActorTopic (compacted) ─▶ ActorConsumer ─▶ actors, actors_by_birthday ─┐
                                            │                                                                │
                                            └─▶ name index (in memory) ─┐                                    ├─▶ read-api ─▶ website + JSON
RSS feeds ─FeedPoller, every 15 min─▶ NewsTopic ──────────────────▶ NewsMatcher ─▶ news (+ by actor, by day) ─┘
                                                                         │
                                                  unprocessable records ─┴─▶ DeadLetterTopic ─▶ alert, replay
```

## Contents

- [Quick start](#quick-start)
- [Design in brief](#design-in-brief)
- [Modules](#modules)
- [Website and API](#website-and-api)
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

This creates the Kafka topics and the Cassandra schema, builds the first actor index
(about a minute), then starts the producer, the consumers and the read API. Loading the
~74,000 actors into Cassandra takes about 10 minutes; news arrives with the next feed poll.

The API answers at **http://localhost:8080/api**, e.g. `/api/born-today`. The website is
`newsreel-web`: run its dev server against this API (its README).

| Command | Purpose |
|---|---|
| `docker compose logs -f news-matcher` | Follow a service |
| `docker compose run --rm index-sync` | Refresh the actor index now (also done daily at 04:00 UTC) |
| `docker compose run --rm index-sync IndexSync --full` | Republish every actor, e.g. after wiping Cassandra |
| `docker compose --profile monitoring up -d` | Add Prometheus, Alertmanager and Grafana ([Monitoring](#monitoring-and-alerts)) |
| `docker compose run --rm cassandra-backup now` | Back up the news now (also done daily, [Backups](#backups)) |
| `docker compose down -v` | Stop and delete all data (backups in `./backups` are kept) |

## Design in brief

- **Cost scales with sources, not actors.** The index is one SPARQL query a day, and news
  is one request per feed per poll. Actors are matched locally, so following ~74,000 actors
  costs the same as following 6 ([ADR-0033](docs/adr/0033-news-first-rss-ingestion.md)).
- **Kafka is the system of record.** The compacted `ActorTopic` *is* the actor index, and
  Cassandra can be rebuilt from Kafka. A downstream failure costs a replay, never a
  re-fetch.
- **At-least-once delivery, made safe by idempotent writes.** Offsets are committed only
  after the Cassandra write, and every write is an upsert on a stable key, so a replay
  converges to the same rows ([ADR-0009](docs/adr/0009-at-least-once-with-idempotent-upserts.md),
  [ADR-0056](docs/adr/0056-stable-article-time-and-tie-safe-paging.md)).
- **No record is silently lost.** A Cassandra failure pauses and retries the partition. A
  record that can never be processed goes to `DeadLetterTopic` with its error, raises an
  alert, and can be replayed ([ADR-0044](docs/adr/0044-dead-letter-topic.md)).
- **Kappa, not Lambda.** There is one streaming path and no batch layer
  ([ADR-0002](docs/adr/0002-kappa-architecture.md)).

The full architecture (C4 views, runtime sequences, delivery semantics, failure modes and
scaling) is in **[`docs/architecture.md`](docs/architecture.md)**, and every decision is
recorded in **[`docs/adr/`](docs/adr/README.md)**.

## Modules

| Module | Runs as | Responsibility |
|---|---|---|
| `newsreel-common` | library | The Kafka wire contract (`Actor`, `Article` and their JSON codec), configuration, metrics |
| `kafka-producer` | `index-sync` (one-shot), `producer` | `IndexSync` publishes the changes to the actor index, and removes actors who left it. `FeedPoller` publishes new feed articles every 5 minutes |
| `stream-processor` | `schema-init` (one-shot), `actor-consumer`, `news-matcher` | `ActorConsumer` stores actors and birthdays. `NewsMatcher` matches articles to actors and labels each link `subject` or `mentioned`. `DeadLetterReplayer` re-sends dead letters |
| `read-api` | `read-api` | Spring Boot 4.1: the JSON API, health, metrics and the operator's dead-letters page |

**How matching works.** Each run of 2–6 consecutive words in an article's title and summary
is looked up in an in-memory name index, so the cost grows with the article, not with the
number of actors. Matching is case-sensitive and whole-word; single-word names are skipped.

**Labels.** An actor named in the headline is the article's `subject`; one named only in
the summary is `mentioned`. When two matched actors share a name, only the better-known
one is kept. On a labelled sample of real articles, these rules raised precision on "this
article is about the actor" from 60% to 81%
([ADR-0039](docs/adr/0039-free-rule-based-role-classifier.md),
[measurement](docs/news-role-comparison.md)).

## Website and API

The website is its own repository, `newsreel-web`, built with Astro, rendered on the server
and served on one origin with this API behind a reverse proxy
([ADR-0068](docs/adr/0068-front-end-in-newsreel-web-with-astro.md)). The read API serves no
public page ([ADR-0072](docs/adr/0072-remove-the-read-api-pages.md)); its endpoints are:

| Endpoint | Returns |
|---|---|
| `GET /api/born-today?date=MM-DD&inNews=true&limit=50&newsPerActor=3` | Actors born on a day (default today, UTC), with their news |
| `GET /api/birthdays?from=MM-DD&days=7&perDay=8` | Consecutive days of birthdays |
| `GET /api/on-this-day?date=MM-DD&limit=50` | Actors who died on a day, with age at death and years since |
| `GET /api/news?before=…&limit=20` | The latest news across all actors, with the actors each article names |
| `GET /api/trending?days=7&limit=10` | Who is trending: recent news counts more, and an actor's usual amount less ([ADR-0055](docs/adr/0055-trending-favours-recent-and-unusual-news.md)), with each one's rank a day earlier and articles per day ([ADR-0063](docs/adr/0063-trending-movement-and-related-actors.md)) |
| `GET /api/search?q=anne+hath&limit=8` | Actors by name, most notable first; close spellings when nothing matches exactly |
| `GET /api/actors/{id}` | One actor by Wikidata id (e.g. `Q36301`) |
| `GET /api/actors/{id}/news?role=subject&limit=20&before=…` | An actor's news, newest first |
| `GET /api/actors/{id}/related?limit=8` | The actors most often named in the same articles over the last 30 days |
| `GET /api/actors/{id}/activity?days=30` | The actor's stories per day over the last 1 to 90 days, today last ([ADR-0077](docs/adr/0077-replies-activity-credits-and-polite-feeds.md)) |
| `GET /api/most-read?limit=10` | The actors most read about on English Wikipedia yesterday ([ADR-0080](docs/adr/0080-known-for-awards-and-most-read.md)) |
| `GET /api/actors/{id}/photo` | The actor's photo from Wikimedia Commons, served by Newsreel; its credit (author, licence, source) is in `/api/actors/{id}` under `photo` ([ADR-0065](docs/adr/0065-actor-photos-from-commons.md)). List entries carry `photo` too: its URL, or `null` ([ADR-0067](docs/adr/0067-read-api-hardening-for-the-front-end.md)) |
| `GET /api/news/{id}` | One article; its summary is the same 240-character standfirst as in lists, or none for a headline-only source (ADR-0075) |
| `GET /api/actors/ids?page=0` | Every actor's id, 10,000 per page, most notable first, for the site's sitemap ([ADR-0073](docs/adr/0073-every-actor-id-for-the-sitemap.md)) |
| `GET /api/status` | The search index's size and age |
| `GET /health` | `200` when up, `503` when Cassandra is unreachable |

Lists are newest first and paged: pass a response's `next` as `before` to get the
following page. Errors are JSON (`400`, `404`, `405`). Operators use two more ports, both
bound to `127.0.0.1`: **8082** for the dead letters ([Dead letters](#dead-letters)), and 8081 for
metrics, which Compose doesn't publish.

## Data model

Keyspace `newsreel`. Each table serves one query
([ADR-0008](docs/adr/0008-cassandra-query-first-data-model.md)):

| Table | Primary key | Serves |
|---|---|---|
| `actors` | `(idActor)` | An actor's profile, with Wikidata's description and Commons image file ([ADR-0060](docs/adr/0060-actor-description-and-image.md)) |
| `actors_by_birthday` | `((monthDay), sitelinks DESC, idActor)` | Actors born on a day, most notable first |
| `news` | `(id)`, the SHA-256 of the link | An article; only articles naming at least one actor are stored |
| `news_by_actor` | `((idActor), publishedAt DESC, newsId)` | An actor's news, each with its role and a short summary ([ADR-0061](docs/adr/0061-standfirst-in-news-lists.md)) |
| `news_by_day` | `((day), publishedAt DESC, newsId)` | The latest news across all actors, one partition per UTC day, with a short summary |

| Kafka topic | Key | Producer → consumers |
|---|---|---|
| `ActorTopic`, compacted, 3 partitions | Wikidata id (`Q…`); a null value removes the actor | `IndexSync` → `ActorConsumer`, `NewsMatcher` |
| `NewsTopic`, 3 partitions, 7 days | SHA-256 of the article link | `FeedPoller` → `NewsMatcher` |
| `DeadLetterTopic`, 1 partition, 30 days | The original key | Both consumers → `DeadLetterReplayer`, read API |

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

There are 11 alert rules, each unit-tested and saying what to do when it fires
([`alerts.yml`](monitoring/prometheus/alerts.yml), [ADR-0045](docs/adr/0045-metrics-and-alerting.md)).
They cover a service down, a dead letter, failing Cassandra writes, consumer lag, a failed
or stale index refresh, failing or silent feeds, read API errors, and a failed or missing
news backup.

**Alerts on Discord.** By default, alerts only show in the UIs. To post them to a Discord
channel:

```bash
# Discord: channel > Edit channel > Integrations > Webhooks > New Webhook > Copy Webhook URL
mkdir -p monitoring/alertmanager/secrets          # gitignored
printf '%s' '<webhook URL>' > monitoring/alertmanager/secrets/discord_webhook_url
echo 'ALERTMANAGER_CONFIG=alertmanager.discord.yml' >> .env    # gitignored
docker compose --profile monitoring up -d alertmanager
```

Never commit the webhook URL: anyone who has it can post to the channel. For Telegram or
email, see the receivers in [`alertmanager.yml`](monitoring/alertmanager/alertmanager.yml).

### Dead letters

A record a consumer can never process is kept in `DeadLetterTopic`, with its error, and
shown at http://localhost:8082/dead-letters.html, on the operator port only: on 8080 it
doesn't exist ([ADR-0059](docs/adr/0059-operator-port-for-dead-letters.md)). Once the cause is
fixed, re-send it:

```bash
docker compose run --rm actor-consumer DeadLetterReplayer --dry-run      # list them
docker compose run --rm actor-consumer DeadLetterReplayer --topic NewsTopic --since 2026-10-01T00:00:00Z
```

### Reprocessing

To re-match the news still in `NewsTopic` (the last 7 days), for example after a matcher
change, replay it from the start. Writes are upserts, so nothing is duplicated:

```bash
docker compose stop news-matcher
docker compose exec kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 \
  --group newsreel-news-matcher --topic NewsTopic --reset-offsets --to-earliest --execute
docker compose start news-matcher
```

### Backups

News older than the feeds' latest items exists only in Cassandra. The `cassandra-backup`
service exports `news`, `news_by_actor` and `news_by_day` daily at 03:00 UTC to
`./backups/newsreel-<time>.tar.gz`, keeps 14 days, and alerts when a backup fails or none
has succeeded for 26 hours ([ADR-0049](docs/adr/0049-daily-news-backup.md),
[ADR-0053](docs/adr/0053-backup-metrics-and-alerts.md)). Every end-to-end run restores
one, so restoring is known to work.

```bash
docker compose run --rm cassandra-backup now                                         # back up now
docker compose run --rm cassandra-backup restore /backups/newsreel-<time>.tar.gz     # restore one
```

`BACKUP_DIR`, `BACKUP_TIMEUTC` and `BACKUP_KEEP_DAYS` change the place, time and retention.
**Backups stay on the same disk until you copy them elsewhere**, e.g. with a nightly
`rclone` to object storage. Actors need no backup: `IndexSync --full` rebuilds them.

### Removals, objections and wrong matches

A person who objects to being listed, an article taken down, a story matched to the wrong
person, a photo to remove, a publisher who opts out: add a line to
`exclusions/exclusions.txt` on the server. The read
API applies it within 30 seconds, everywhere; the pipeline never brings it back
([ADR-0075](docs/adr/0075-removals-and-publishers-text.md), [ADR-0076](docs/adr/0076-removals-at-once-and-in-full.md)). The format and the step-by-step
procedure are in [`exclusions/README.md`](exclusions/README.md).

### Replies

A person named on the site can ask for their reply to be published (the right of reply).
Add `replies/Q123.txt` on the server, with their text word for word: the read API shows it
on their profile within 30 seconds, without a release
([ADR-0077](docs/adr/0077-replies-activity-credits-and-polite-feeds.md)). The format and the
legal limits are in [`replies/README.md`](replies/README.md).

### Off-site copy

In production, `offsite-copy` mirrors the backups, the exclusions, the replies and `.env`
to an encrypted remote every day ([ADR-0078](docs/adr/0078-council-fixes-before-launch.md)).
Set it up once with [`deploy/rclone/README.md`](deploy/rclone/README.md); production doesn't
start without it. A restore keeps each news row's two-year expiry and leaves out removals.

### Voice

`voice` ([`voice/`](voice/server.py)) speaks the website post studio's voice-overs in English
with Kokoro-82M, on this server: `POST /speak` with `{"text", "voice", "speed"}` answers a
WAV. Only the studio instance reaches it, as `VOICE_URL`, on an internal network with no way out; it
has no published port and no Caddy route. The text is the owner's own sentence, never a
publisher's headline, and is never logged
([ADR-0092](docs/adr/0092-voice-service-for-the-post-studio.md)). Always on in production;
locally with `docker compose --profile voice up -d voice`.

### Instagram auto-poster

Every few hours, `autopost` (newsreel-web [`tools/autopost`](../newsreel-web/tools/autopost/README.md))
makes the next actor reel in `studio`, a second copy of the website with its post studio on
(`STUDIO=1`; the public `web` answers 404 for `/studio`), sends a preview to the owner's
Discord channel through the server's existing webhook (send-only, no bot) with a one-time
approval link, and publishes the reel on Instagram once the owner taps Publish on that page
(Skip, or no answer in 100 minutes: skipped; "Use my sentence" makes it again with the owner's
words and sends a new link). The queue is the week's top 10, then the actors born today; no one
twice in 7 days, never someone who has died, never a publisher's headline. Neither service has
a published port; Caddy routes only `/_approve/*` to `autopost`, on the `approve` network it
shares with nothing else, and its access log writes `/_approve/REDACTED` for the token. Dry
run (nothing sent to Instagram) until the owner turns it off
([ADR-0093](docs/adr/0093-instagram-auto-poster-with-discord-approval.md)). A Discord bot can
approve instead (`"approval": "bot"`, the newsreel-web README).

The owner's one-time steps:

1. Instagram: switch the account to a professional account; on developers.facebook.com create
   an app with **Instagram API with Instagram login**, add the account as an Instagram tester
   and accept the invitation in the app; generate its long-lived token with
   `instagram_business_basic` and `instagram_business_content_publish`, and note its user id.
2. Discord: nothing new. The messages go through `deploy/notify/secrets/visits_webhook_url`
   (else the alerts' `monitoring/alertmanager/secrets/discord_webhook_url`), mounted read-only.
3. On the server, install the two helpers (`tr -d '' < deploy/autopost/<name> | sudo tee
   /usr/local/bin/<name>`, then `chmod 755`), and run `ssh -t newsreel sudo
   newsreel-autopost-setup`: "Approval: link or bot?" (Enter: link), then each value without
   showing it; it writes `autopost/autopost.json` (mode 600), dry run on, and lets the
   container's user (uid 1001) read the webhook's file (an ACL; the `acl` package).
4. `sudo newsreel-autopost run-now`, open the link on Discord, check `sudo newsreel-autopost logs`.
5. Run the setup again and answer `no` to dry run. `newsreel-autopost status`, `pause` and
   `resume` from then on. Start with a post every 6 hours or more: a new account posting
   many times a day can lose reach.

### Health and resources

The pipeline services, the read API and the backup service have health checks
(`docker compose ps` shows `healthy`). Every service has a memory cap, so one can't starve
the others; the application JVMs use a 256 MB heap within a 512 MB cap. Logs are rotated
at 3 × 10 MB per service.

## Configuration

The pipeline modules read `config.properties` from their jar, and the read API reads
`application.properties`. **Any key can be overridden by an environment variable** named
after it: `kafka.broker` becomes `KAFKA_BROKER`. The read API follows Spring's rules, e.g.
`SPRING_CASSANDRA_CONTACTPOINTS`.

| Key | Default | Purpose |
|---|---|---|
| `kafka.broker` | `localhost:9092` | Kafka bootstrap servers |
| `cassandra.host`, `cassandra.port`, `cassandra.keyspace` | `localhost`, `9042`, `newsreel` | Cassandra |
| `cassandra.datacenter`, `cassandra.requestTimeoutSeconds` | `datacenter1`, `12` | Local datacenter and per-request timeout |
| `index.minSitelinks` | `5` | Notability threshold: the minimum number of Wikipedia articles about an actor |
| `index.syncTimeUtc` | `04:00` | Daily refresh time; `index.schedule=false` turns it off |
| `index.maxRemovalPercent` | `5` | A refresh that would remove more of the index than this withholds the removals |
| `news.feeds`, `news.pollMinutes` | 6 feeds, `5` | Feeds polled, and how often. ET Online was dropped: its RSS terms forbid this use ([ADR-0081](docs/adr/0081-legal-review-fixes.md)) |
| `news.headlineOnlySources` (`NEWS_HEADLINEONLYSOURCES`) | PMC's four: `variety.com`, `deadline.com`, `hollywoodreporter.com`, `indiewire.com` | Sources shown as a headline and a link only: no summary is stored or shown, until the publisher agrees in writing. Compose sets it once for the pipeline and the read API ([ADR-0075](docs/adr/0075-removals-and-publishers-text.md), ADR-0081) |
| `BOT_INFO_URL` | unset | The page that explains Newsreel's bot (the website's `/bot`), sent in every User-Agent. Set it before launch: Wikimedia asks for a contact (ADR-0081) |
| `exclusions.file` (`EXCLUSIONS_FILE`) | unset | The removals, objections and wrong matches list; Compose mounts `exclusions/` (ADR-0075) |
| `replies.dir` (`REPLIES_DIR`) | unset | The published replies, one file per person; Compose mounts `replies/` (ADR-0077) |
| `news.retentionDays` | `730` | News rows expire this long after the article's publication (ADR-0077) |
| `matcher.minIndexNames` | `10000` | `NewsMatcher` waits until its index holds this many names |
| `metrics.port` | `9404` | Metrics endpoint of each pipeline service |
| `search.refresh-interval` (`SEARCH_REFRESHINTERVAL`) | `PT5M` | How often the read API rebuilds its search index. Every minute instead while the actors are still loading (the index is empty, or grew by more than 1%) |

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
# The read API on sample data, at http://localhost:8080/api: newsreel-web's dev server
# reads it, so the whole site runs without Docker.
mvn -q -f read-api/pom.xml exec:java -Dexec.classpathScope=test -Dexec.mainClass=readapi.DevServer
# Fetch and parse the actor index, or poll the feeds once, without publishing
mvn -q -f kafka-producer/pom.xml exec:java -Dexec.mainClass=IndexSync  -Dexec.args="--dry-run"
mvn -q -f kafka-producer/pom.xml exec:java -Dexec.mainClass=FeedPoller -Dexec.args="--once --dry-run"
```

To run a module from an IDE, point it at the Compose stack, which publishes Kafka on
`localhost:9092` and Cassandra on `localhost:9042`.

**CI** ([`.github/workflows`](.github/workflows)): `CI` runs the build, the tests and the
monitoring config checks. `End-to-end` starts the whole stack after each merge to `develop`,
every Monday, on demand, and on PRs labelled `e2e`, and checks it in 12 stages, from the index in
Cassandra to an alert reaching Alertmanager
([ADR-0040](docs/adr/0040-end-to-end-checks-in-github-actions.md),
[ADR-0064](docs/adr/0064-end-to-end-on-merge-and-on-demand.md)).
`Mirror images` copies the Docker Hub images the stack uses to the repository's GitHub registry,
which CI reads without Docker Hub's rate limits; local runs still pull from Docker Hub
([ADR-0062](docs/adr/0062-ci-pulls-images-from-github-registry.md)).

Changes go through pull requests to `develop`, as
[Conventional Commits](https://www.conventionalcommits.org/), and every commit must build.
Decisions that are expensive to reverse get an ADR; ADRs are never edited, only superseded.

## Limitations

- **Matching is name-based.** It misses other spellings and single-word names, and an
  article's real subject when it's named only in the summary.
- **An actor is someone whose Wikidata description is about acting** (or comedy, filmmaking,
  presenting), so a politician or a singer who once acted is left out
  ([ADR-0074](docs/adr/0074-actors-by-their-description.md)). It's a rule on English text: a
  real actor described only by another trade is left out until Wikidata's description changes.
  The index depends on QLever, a research service with no uptime guarantee
  ([ADR-0035](docs/adr/0035-qlever-for-the-actor-index.md)).
- **Single node, development-grade.** Kafka has one broker and Cassandra one replica. Kafka
  and Cassandra have no authentication, so Compose binds every port to `127.0.0.1`.
- **Not ready to face the internet as is.** The API has no authentication or rate limiting.
  Exposing it needs a TLS reverse proxy in front of port 8080 only; the operator port
  (8082) must stay private.
- **Kafka and Cassandra aren't measured** directly: their problems show up as failing
  writes, lag or a service down.
- **No movie data**: there's no filmography or rating source
  ([ADR-0037](docs/adr/0037-remove-imdb8-and-csv-seed-tier.md)).

## Documentation

| Document | Contents |
|---|---|
| [`docs/architecture.md`](docs/architecture.md) | Context, containers, components, runtime sequences, data model, delivery semantics, failure modes, scaling |
| [`docs/adr/`](docs/adr/README.md) | Architecture decision records, and which are in force |
| [`docs/news-role-comparison.md`](docs/news-role-comparison.md) | Rule-based vs LLM-based relevance labelling, measured on the same articles |
| [`SECURITY.md`](SECURITY.md) | How to report a vulnerability, and the security model |

## License

[MIT](LICENSE). Actor data comes from [Wikidata](https://www.wikidata.org/) (CC0); news
headlines and links belong to their publishers.
