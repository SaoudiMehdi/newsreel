# Architecture Decision Records

An ADR captures a single architecturally significant decision: the forces that made it
necessary, what was chosen, what was rejected, and what the team now has to live with.
ADRs are **append-only** — a decision that no longer holds is not edited, it is superseded
by a new record. The history of how the system got here is as valuable as its current
shape.

See [`docs/architecture.md`](../architecture.md) for the system-wide view these records
feed into.

> **This index is the authoritative status of every record.** An ADR file is never edited
> once written, so the status line inside it is its status *on the day it was written*.
> A record that says "Accepted" or "Proposed" in its own header may since have been
> superseded or implemented: the table below says which
> ([ADR-0057](0057-the-index-holds-the-current-status.md)).

---

## Status values

| Status | Meaning |
|---|---|
| **Accepted** | In force and reflected in the code on `develop` |
| **Proposed** | Agreed direction, **not implemented** — do not read as a description of the system |
| **Implemented by ADR-NNNN** | A proposal that a later record carried out, often with changes: read the later record for what was built |
| **Superseded by ADR-NNNN** | Replaced (or, for a proposal, dropped in favour of another): no longer describes the system. Kept for the record |
| **Rejected** | Considered and declined; recorded so it is not relitigated |

> Records 0001–0017 are **retrospective**. The decisions were made during initial
> development (commits `9f8b02f` … `965a734`); they were written up on 2026-09-27 to make
> the reasoning legible. The `Date` field is the date of *recording*, and each record
> states plainly whether the reasoning is reconstructed.

---

## Index

### Foundations

| ADR | Title | Status |
|---|---|---|
| [0001](0001-record-architecture-decisions.md) | Record architecture decisions | Accepted — amended by [0057](0057-the-index-holds-the-current-status.md): this index, not the file, holds the current status |
| [0002](0002-kappa-architecture.md) | Adopt a Kappa (stream-only) architecture | Accepted |
| [0003](0003-kafka-as-ingestion-buffer.md) | Use Kafka as the ingestion buffer between API and processing | Accepted |

### Messaging and contracts

| ADR | Title | Status |
|---|---|---|
| [0004](0004-topic-per-entity-keyed-by-id.md) | One topic per entity type, keyed by entity ID | Accepted |
| [0005](0005-json-wire-format.md) | Use plain JSON strings as the Kafka wire format | Accepted — the codec now lives in the shared module ([0031](0031-shared-module-owns-wire-codec.md)) |

### Stream processing

| ADR | Title | Status |
|---|---|---|
| [0006](0006-spark-streaming-dstream-api.md) | Pin Spark 1.6.2 / Scala 2.10 and the DStream API | Superseded by [0026](0026-replace-spark-with-plain-kafka-consumers.md) |
| [0007](0007-kafka-direct-stream.md) | Consume Kafka via the direct stream, not a receiver | Superseded by [0026](0026-replace-spark-with-plain-kafka-consumers.md) |
| [0010](0010-driver-side-cassandra-writes.md) | Write to Cassandra from the driver via `collect()` | Superseded by [0026](0026-replace-spark-with-plain-kafka-consumers.md) |
| [0017](0017-one-spark-application-per-topic.md) | One Spark application per topic | Superseded by [0026](0026-replace-spark-with-plain-kafka-consumers.md), which keeps its one-process-per-topic pattern |
| [0026](0026-replace-spark-with-plain-kafka-consumers.md) | Replace Spark with plain Kafka consumers | **Accepted** |

### Storage and correctness

| ADR | Title | Status |
|---|---|---|
| [0008](0008-cassandra-query-first-data-model.md) | Cassandra with a query-first, all-`text` data model | Accepted — except `actors_by_birthday.sitelinks`, an `int` so it sorts ([0032](0032-wikidata-actor-index.md)) |
| [0009](0009-at-least-once-with-idempotent-upserts.md) | At-least-once delivery with idempotent upserts | Accepted — extended to re-published articles by [0056](0056-stable-article-time-and-tie-safe-paging.md) |
| [0012](0012-csv-local-cache-tier.md) | Keep a CSV cache/seed tier in the repository | Superseded by [0037](0037-remove-imdb8-and-csv-seed-tier.md) (the tier was removed) |

### Ingestion and enrichment

| ADR | Title | Status |
|---|---|---|
| [0011](0011-api-key-pool-rotation.md) | Pool API keys and rotate on rate-limit detection | Superseded by [0037](0037-remove-imdb8-and-csv-seed-tier.md) (the keyed provider was removed) |
| [0014](0014-wall-clock-news-replay-scheduler.md) | Replay news on a wall-clock schedule | Superseded by [0033](0033-news-first-rss-ingestion.md), implemented by [0036](0036-feedpoller-and-newsmatcher.md) |
| [0015](0015-frequency-based-tag-extraction.md) | Extract tags by stopword-filtered word frequency | Superseded by [0033](0033-news-first-rss-ingestion.md), implemented by [0036](0036-feedpoller-and-newsmatcher.md) |

### Build and operations

| ADR | Title | Status |
|---|---|---|
| [0013](0013-env-vars-for-secrets.md) | Secrets in environment variables, config in properties files | Accepted |
| [0016](0016-standalone-maven-modules.md) | Two standalone Maven modules, no parent POM | Superseded by [0024](0024-parent-pom-and-shared-module.md), implemented by [0031](0031-shared-module-owns-wire-codec.md) |
| [0029](0029-java-21-and-dependency-refresh.md) | Upgrade to Java 21 and refresh dependency versions | **Accepted** |
| [0031](0031-shared-module-owns-wire-codec.md) | Implement ADR-0024 with parent-managed versions and a codec-owning shared module | **Accepted** — implements and amends 0024 |
| [0034](0034-docker-compose-kraft-java21.md) | Implement ADR-0021 with KRaft Kafka and Java 21 images | **Accepted** — implements and amends 0021 |
| [0035](0035-qlever-for-the-actor-index.md) | Query the actor index through QLever | **Accepted** — implements and amends 0032; amended by [0060](0060-actor-description-and-image.md): description and image |
| [0036](0036-feedpoller-and-newsmatcher.md) | Implement ADR-0033 with FeedPoller and a token-sequence NewsMatcher | **Accepted** — implements 0033, amends 0035's query (`mul` labels) |
| [0037](0037-remove-imdb8-and-csv-seed-tier.md) | Remove the imdb8 provider and the CSV seed tier | **Accepted** — carries out the retirement planned in 0032/0033 |
| [0039](0039-free-rule-based-role-classifier.md) | Label each matched actor's role (subject/mentioned) with free rules | **Accepted** — extends 0036; 0038 rejected (0091) |
| [0040](0040-end-to-end-checks-in-github-actions.md) | Run the pipeline end to end in GitHub Actions (and fix the startup race it guards) | **Accepted** — first runs on the PR that adds it |
| [0041](0041-daily-index-refresh-in-the-producer.md) | Refresh the actor index daily inside the producer process | **Accepted** — schedules 0032/0035's daily index; checked end to end (0040) |
| [0042](0042-delta-index-sync.md) | Publish only the changes to the actor index, and remove actors who leave it | **Accepted** — makes 0041's daily refresh cheap; closes "never removes anyone" |
| [0043](0043-read-api-and-page.md) | A Spring Boot read API and page over the serving tables | **Accepted** — implements 0022 with changes (0022 not edited) |
| [0044](0044-dead-letter-topic.md) | Keep unprocessable records in a dead-letter topic, and replay them | **Accepted** — implements 0020 with changes (0020 not edited); amended by [0059](0059-operator-port-for-dead-letters.md): served on the operator port only |
| [0045](0045-metrics-and-alerting.md) | Measure the pipeline with Micrometer, alert with Prometheus and Alertmanager | **Accepted** — implements 0023 with changes (0023 not edited) |
| [0046](0046-wikidata-id-as-actor-identity.md) | Identify actors by their Wikidata id, not their IMDb id | **Accepted** — amends 0032 and 0035 (not edited): new key, IMDb id optional |
| [0047](0047-rename-to-newsreel.md) | Rename the project to Newsreel | **Accepted** — repository, modules, packages, keyspace, groups, images |
| [0048](0048-cassandra-driver-4.md) | Move the pipeline to the Cassandra Java driver 4.x | **Accepted** — implements 0030 with changes (0030 not edited) |
| [0049](0049-daily-news-backup.md) | Back up the news tables daily, and test the restore in CI | **Accepted** — the only data that can't be rebuilt |
| [0050](0050-actor-search-and-ui-release-1.md) | Search actors from an in-memory index, and add actor, week and about pages | **Accepted** — UI release 1; no pipeline change |
| [0051](0051-latest-news-feed-and-trending.md) | A cross-actor news feed and trending actors, from a news_by_day table | **Accepted** — UI release 2; NewsMatcher writes one more table |
| [0052](0052-on-this-day-from-the-search-index.md) | "On this day" (who died on a date) from the read API's in-memory index, not a new table | **Accepted** — UI release 3; no pipeline change |
| [0053](0053-backup-metrics-and-alerts.md) | Expose the news backup's state as metrics, and alert on a failed or missing backup | **Accepted** — closes 0049's "logged, not alerted" (0049 not edited) |
| [0054](0054-typo-tolerant-search.md) | Tolerate typos in actor search, only when nothing matches exactly | **Accepted** — extends 0050 (not edited); amended by [0058](0058-fuzz-every-word-with-a-letter-bound.md): every word is fuzzed |
| [0055](0055-trending-favours-recent-and-unusual-news.md) | Score trending by recent news, relative to each actor's usual amount | **Accepted** — replaces 0051's plain count (0051 not edited) |
| [0056](0056-stable-article-time-and-tie-safe-paging.md) | Keep each article's first stored time, and page news by (publishedAt, newsId) | **Accepted** — makes 0009's convergence hold for re-published articles; amends 0036, 0043 and 0051 (not edited) |
| [0057](0057-the-index-holds-the-current-status.md) | The index, not the ADR file, holds each record's current status | **Accepted** — amends 0001 (not edited) |
| [0058](0058-fuzz-every-word-with-a-letter-bound.md) | Fuzz every query word in the typo pass, behind a letter-count bound | **Accepted** — amends 0054 (not edited) |
| [0059](0059-operator-port-for-dead-letters.md) | Serve the dead letters on an operator port, never on the public one | **Accepted** — amends 0044 (not edited) |
| [0060](0060-actor-description-and-image.md) | Carry each actor's Wikidata description and Commons image through the index | **Accepted** — amends 0032 and 0035 (not edited) |
| [0061](0061-standfirst-in-news-lists.md) | Copy a short standfirst into the news list tables | **Accepted** — extends 0051 (not edited) |
| [0062](0062-ci-pulls-images-from-github-registry.md) | CI pulls Docker Hub images from the repository's GitHub registry | **Accepted** — CI only; local runs unchanged |
| [0063](0063-trending-movement-and-related-actors.md) | Trending movement and sparklines, and related actors, from news_by_day | **Accepted** — extends 0051 and 0055 (not edited) |
| [0064](0064-end-to-end-on-merge-and-on-demand.md) | End-to-end checks run on merge, weekly and on demand, not on every PR | **Accepted** — narrows when 0040's job runs (not edited) |
| [0065](0065-actor-photos-from-commons.md) | Actor photos from Wikimedia Commons, served by Newsreel with their credit | **Accepted** — builds on 0060 (not edited) |
| [0066](0066-image-build-cache-in-github-actions.md) | End-to-end images built with a layer cache in GitHub Actions, never published | **Accepted** — follows 0062 |
| [0067](0067-read-api-hardening-for-the-front-end.md) | Read API hardening before the front end: photo deadlines, single-flight caches, JSON errors | **Accepted** — amends 0063 and 0065 (not edited) |
| [0068](0068-front-end-in-newsreel-web-with-astro.md) | The front end moves to newsreel-web, built with Astro, behind one origin | **Accepted** — follows 0050 for the new site (0050 not edited); the old pages removed by [0072](0072-remove-the-read-api-pages.md) |
| [0069](0069-profile-never-fails-on-its-photo.md) | A profile never fails because of its photo, and a failed cache build releases its waiters | **Accepted** — fixes 0067 (not edited) |
| [0070](0070-news-actor-photos-and-trending-headlines.md) | Photos for the actors in the news feed, and a headline for each trending actor | **Accepted** — extends 0051, 0063 and 0067 (not edited) |
| [0072](0072-remove-the-read-api-pages.md) | Remove the read API's own pages; newsreel-web is the website | **Accepted** — carries out 0068's removal of the old pages (0068 not edited) |
| [0073](0073-every-actor-id-for-the-sitemap.md) | Every actor's id, a page at a time, for the site's sitemap | **Accepted** — extends 0050 (not edited) |
| [0074](0074-actors-by-their-description.md) | An actor is someone whose description is about acting | **Accepted** — narrows 0032's selection (not edited) |
| [0075](0075-removals-and-publishers-text.md) | Removals that stay removed, and only a standfirst of publishers' text | **Accepted** — extends 0042 and 0061 (not edited); completed by [0076](0076-removals-at-once-and-in-full.md) |
| [0076](0076-removals-at-once-and-in-full.md) | Removals take effect at once and in full | **Accepted** — completes 0075 (not edited) |
| [0077](0077-replies-activity-credits-and-polite-feeds.md) | Replies, true activity counts, full photo credits, polite feed reading and two years of news | **Accepted** — extends 0033, 0065 and 0075 (not edited) |
| [0078](0078-council-fixes-before-launch.md) | Fixes before launch from the second council review | **Accepted** — completes 0071 (updated) and amends 0075 and 0077 (not edited) |
| [0079](0079-the-feed-shows-stories-about-an-actor.md) | The feed shows stories about an actor; a mention stays on the actor's page | **Accepted** — narrows 0051 and 0070 (not edited) |
| [0080](0080-known-for-awards-and-most-read.md) | What an actor is known for, their awards, and Wikipedia's most read | **Accepted** — extends 0032 and 0051 (not edited) |
| [0081](0081-legal-review-fixes.md) | Fixes from the pre-launch legal review: sensitive stories, publishers, the bot | **Accepted** — narrows 0070 and 0075 (not edited) |
| [0082](0082-services-exit-when-a-thread-dies.md) | A service exits when one of its threads dies | **Accepted** |
| [0083](0083-bbc-news-feed-and-valnet-headline-only.md) | BBC News as a source, and Collider and Screen Rant headline-only | **Accepted** — narrows 0081 (not edited) |
| [0084](0084-known-for-awards-and-longest-name.md) | What ranks "known for" and awards, and the longest name wins | **Accepted** — refines 0080 (not edited) |
| [0085](0085-security-hardening-before-launch.md) | Security hardening before launch | **Accepted** — narrows 0071 (not edited) |
| [0086](0086-production-restart-and-bot-contact.md) | Kafka and Cassandra restart, and production requires the bot's contact | **Accepted** — completes 0071 and 0081 (not edited) |
| [0087](0087-what-pmc-and-valnet-terms-allow.md) | What PMC's and Valnet's terms allow, read from their own pages | **Accepted** — narrows 0081 and 0083 (not edited) |
| [0088](0088-remembered-in-a-year.md) | "Remembered in" a year, from the same in-memory index | **Accepted** |
| [0089](0089-the-newsreel-10-archive.md) | The Newsreel 10's archive, recomputed per week, not stored | **Accepted** |
| [0090](0090-the-newsreel-10-guards.md) | The Newsreel 10's guards: per publisher, repeats, sensitive stories | **Accepted** — amends 0081 and 0055 (not edited) |
| [0091](0091-no-ai-on-publishers-content.md) | No AI on the publishers' content | **Accepted** — rejects 0038 |
| [0092](0092-voice-service-for-the-post-studio.md) | Speak the post studio's voice-overs on the server, with Kokoro | **Accepted** |
| [0093](0093-instagram-auto-poster-with-discord-approval.md) | Post the studio's actor reels to Instagram from the server, after the owner's approval on Discord | **Accepted** |
| [0094](0094-cloudflare-cdn-in-front-of-the-origin.md) | Put Cloudflare's CDN in front of the server | **Proposed** — prepared, not applied (runbook: docs/runbooks/cloudflare-cutover.md); amends 0071 and 0085 (not edited) |

### Proposals and how they ended

Records written as proposals. Most were later carried out by another record, often with
changes; the status says which one to read for what was built.

| ADR | Title | Status |
|---|---|---|
| [0018](0018-migrate-to-structured-streaming.md) | Migrate to Spark 3.5 Structured Streaming | Superseded by [0026](0026-replace-spark-with-plain-kafka-consumers.md) — never implemented: Spark was removed instead |
| [0019](0019-avro-and-schema-registry.md) | Adopt Avro and a Schema Registry | **Proposed** — lower priority (see 0026's Notes); the wire format is still JSON ([0005](0005-json-wire-format.md)) |
| [0020](0020-dead-letter-topic.md) | Add a dead-letter topic | Implemented by [0044](0044-dead-letter-topic.md) |
| [0021](0021-docker-compose-local-environment.md) | Containerise the stack with Docker Compose | Implemented by [0034](0034-docker-compose-kraft-java21.md) |
| [0022](0022-read-api-over-cassandra.md) | Expose a read API over Cassandra | Implemented by [0043](0043-read-api-and-page.md) |
| [0023](0023-observability-stack.md) | Adopt Prometheus and Grafana for observability | Implemented by [0045](0045-metrics-and-alerting.md) |
| [0024](0024-parent-pom-and-shared-module.md) | Introduce a parent POM and a shared module | Implemented by [0031](0031-shared-module-owns-wire-codec.md) |
| [0025](0025-llm-news-enrichment-agent.md) | Add an LLM-based news enrichment agent (async, cache-gated) | Superseded by [0028](0028-general-news-api-with-inline-relevance-agent.md) — never implemented |
| [0027](0027-tmdb-as-sole-data-provider.md) | TMDB as the sole external metadata provider | Superseded by [0032](0032-wikidata-actor-index.md) — never implemented: Wikidata became the source |
| [0028](0028-general-news-api-with-inline-relevance-agent.md) | General news API + inline relevance/enrichment agent | Superseded by [0033](0033-news-first-rss-ingestion.md) (news from RSS) and [0038](0038-llm-article-enrichment.md) (enrichment) — never implemented |
| [0030](0030-datastax-driver-4-migration.md) | Migrate to the DataStax Java Driver 4.x | Implemented by [0048](0048-cassandra-driver-4.md) |
| [0032](0032-wikidata-actor-index.md) | Build the actor index and birthdays from Wikidata | Implemented by [0035](0035-qlever-for-the-actor-index.md), amended by [0046](0046-wikidata-id-as-actor-identity.md) |
| [0033](0033-news-first-rss-ingestion.md) | Ingest news continuously from RSS feeds and match actors locally | Implemented by [0036](0036-feedpoller-and-newsmatcher.md) |
| [0038](0038-llm-article-enrichment.md) | Enrich matched articles with one structured Claude call | **Rejected** (0091): publishers' terms forbid AI on their content; `eval/` removed |
| [0071](0071-deploy-on-one-server-with-compose-and-caddy.md) | Deploy Newsreel on one server with Docker Compose, Caddy as the only public entry | **Proposed** — the owner chose the shape; `docker-compose.prod.yml` and `deploy/Caddyfile` are written, with the domain in `NEWSREEL_DOMAIN`; provider, size and domain still to choose; not deployed |

---

## Writing a new one

1. Copy [`0000-template.md`](0000-template.md) to `NNNN-short-kebab-title.md`, taking the
   next free number. Numbers are never reused.
2. Fill in **Context** with the forces, not the solution. If the context does not make the
   decision feel almost inevitable, the context is incomplete.
3. Record consequences honestly — including the ones you dislike. An ADR whose
   consequences are all positive is marketing, not engineering.
4. Add a row to the index above.
5. If it replaces, implements or amends an existing record, say so in the new record, and
   update **that record's row in this index** (Superseded by / Implemented by / amended by).
   **Never edit the old record's file**, not even its status line
   ([ADR-0057](0057-the-index-holds-the-current-status.md)).

## When a decision needs an ADR

Write one when the decision is expensive to reverse, when it constrains future choices,
or when the next person will ask "why on earth is it done this way?".

Skip it for choices that are cheap to change and locally scoped — a library version bump,
a naming convention, a refactor that preserves behaviour.
