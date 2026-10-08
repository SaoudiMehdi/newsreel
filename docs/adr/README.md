# Architecture Decision Records

An ADR captures a single architecturally significant decision: the forces that made it
necessary, what was chosen, what was rejected, and what the team now has to live with.
ADRs are **append-only** — a decision that no longer holds is not edited, it is superseded
by a new record. The history of how the system got here is as valuable as its current
shape.

See [`docs/architecture.md`](../architecture.md) for the system-wide view these records
feed into.

---

## Status values

| Status | Meaning |
|---|---|
| **Accepted** | In force and reflected in the code on `develop` |
| **Proposed** | Agreed direction, **not implemented** — do not read as a description of the system |
| **Superseded by ADR-NNNN** | Was in force; replaced. Kept for the record |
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
| [0001](0001-record-architecture-decisions.md) | Record architecture decisions | Accepted |
| [0002](0002-kappa-architecture.md) | Adopt a Kappa (stream-only) architecture | Accepted |
| [0003](0003-kafka-as-ingestion-buffer.md) | Use Kafka as the ingestion buffer between API and processing | Accepted |

### Messaging and contracts

| ADR | Title | Status |
|---|---|---|
| [0004](0004-topic-per-entity-keyed-by-id.md) | One topic per entity type, keyed by entity ID | Accepted |
| [0005](0005-json-wire-format.md) | Use plain JSON strings as the Kafka wire format | Accepted |

### Stream processing

| ADR | Title | Status |
|---|---|---|
| [0006](0006-spark-streaming-dstream-api.md) | Pin Spark 1.6.2 / Scala 2.10 and the DStream API | Superseded by [0026](0026-replace-spark-with-plain-kafka-consumers.md) |
| [0007](0007-kafka-direct-stream.md) | Consume Kafka via the direct stream, not a receiver | Superseded by [0026](0026-replace-spark-with-plain-kafka-consumers.md) |
| [0010](0010-driver-side-cassandra-writes.md) | Write to Cassandra from the driver via `collect()` | Superseded by [0026](0026-replace-spark-with-plain-kafka-consumers.md) |
| [0017](0017-one-spark-application-per-topic.md) | One Spark application per topic | Accepted — pattern carried forward into [0026](0026-replace-spark-with-plain-kafka-consumers.md) |
| [0026](0026-replace-spark-with-plain-kafka-consumers.md) | Replace Spark with plain Kafka consumers | **Accepted** |

### Storage and correctness

| ADR | Title | Status |
|---|---|---|
| [0008](0008-cassandra-query-first-data-model.md) | Cassandra with a query-first, all-`text` data model | Accepted |
| [0009](0009-at-least-once-with-idempotent-upserts.md) | At-least-once delivery with idempotent upserts | Accepted |
| [0012](0012-csv-local-cache-tier.md) | Keep a CSV cache/seed tier in the repository | Accepted (see [0027](0027-tmdb-as-sole-data-provider.md)) |

### Ingestion and enrichment

| ADR | Title | Status |
|---|---|---|
| [0011](0011-api-key-pool-rotation.md) | Pool API keys and rotate on rate-limit detection | Accepted (see [0027](0027-tmdb-as-sole-data-provider.md)) |
| [0014](0014-wall-clock-news-replay-scheduler.md) | Replay news on a wall-clock schedule | Accepted — unaffected by 0026–0028 |
| [0015](0015-frequency-based-tag-extraction.md) | Extract tags by stopword-filtered word frequency | Accepted (see [0028](0028-general-news-api-with-inline-relevance-agent.md)) |

### Build and operations

| ADR | Title | Status |
|---|---|---|
| [0013](0013-env-vars-for-secrets.md) | Secrets in environment variables, config in properties files | Accepted |
| [0016](0016-standalone-maven-modules.md) | Two standalone Maven modules, no parent POM | Accepted |
| [0029](0029-java-21-and-dependency-refresh.md) | Upgrade to Java 21 and refresh dependency versions | **Accepted** |
| [0031](0031-shared-module-owns-wire-codec.md) | Implement ADR-0024 with parent-managed versions and a codec-owning shared module | **Accepted** — implements and amends 0024 |
| [0034](0034-docker-compose-kraft-java21.md) | Implement ADR-0021 with KRaft Kafka and Java 21 images | **Accepted** — implements and amends 0021; not yet run end-to-end |
| [0035](0035-qlever-for-the-actor-index.md) | Query the actor index through QLever | **Accepted** — implements and amends 0032; not yet run end-to-end |
| [0036](0036-feedpoller-and-newsmatcher.md) | Implement ADR-0033 with FeedPoller and a token-sequence NewsMatcher | **Accepted** — implements 0033, amends 0035's query (`mul` labels); not yet run end-to-end |
| [0037](0037-remove-imdb8-and-csv-seed-tier.md) | Remove the imdb8 provider and the CSV seed tier | **Accepted** — carries out the retirement planned in 0032/0033 |
| [0039](0039-free-rule-based-role-classifier.md) | Label each matched actor's role (subject/mentioned) with free rules | **Accepted** — extends 0036; the paid 0038 stays an option |
| [0040](0040-end-to-end-checks-in-github-actions.md) | Run the pipeline end to end in GitHub Actions (and fix the startup race it guards) | **Accepted** — first runs on the PR that adds it |
| [0041](0041-daily-index-refresh-in-the-producer.md) | Refresh the actor index daily inside the producer process | **Accepted** — schedules 0032/0035's daily index; checked end to end (0040) |
| [0042](0042-delta-index-sync.md) | Publish only the changes to the actor index, and remove actors who leave it | **Accepted** — makes 0041's daily refresh cheap; closes "never removes anyone" |
| [0043](0043-read-api-and-page.md) | A Spring Boot read API and page over the serving tables | **Accepted** — implements 0022 with changes (0022 not edited) |
| [0044](0044-dead-letter-topic.md) | Keep unprocessable records in a dead-letter topic, and replay them | **Accepted** — implements 0020 with changes (0020 not edited) |
| [0045](0045-metrics-and-alerting.md) | Measure the pipeline with Micrometer, alert with Prometheus and Alertmanager | **Accepted** — implements 0023 with changes (0023 not edited) |
| [0046](0046-wikidata-id-as-actor-identity.md) | Identify actors by their Wikidata id, not their IMDb id | **Accepted** — amends 0032 and 0035 (not edited): new key, IMDb id optional |
| [0047](0047-rename-to-newsreel.md) | Rename the project to Newsreel | **Accepted** — repository, modules, packages, keyspace, groups, images |
| [0048](0048-cassandra-driver-4.md) | Move the pipeline to the Cassandra Java driver 4.x | **Accepted** — implements 0030 with changes (0030 not edited) |
| [0049](0049-daily-news-backup.md) | Back up the news tables daily, and test the restore in CI | **Accepted** — the only data that can't be rebuilt |
| [0050](0050-actor-search-and-ui-release-1.md) | Search actors from an in-memory index, and add actor, week and about pages | **Accepted** — UI release 1; no pipeline change |
| [0051](0051-latest-news-feed-and-trending.md) | A cross-actor news feed and trending actors, from a news_by_day table | **Accepted** — UI release 2; NewsMatcher writes one more table |
| [0052](0052-on-this-day-from-the-search-index.md) | "On this day" (who died on a date) from the read API's in-memory index, not a new table | **Accepted** — UI release 3; no pipeline change |
| [0053](0053-backup-metrics-and-alerts.md) | Expose the news backup's state as metrics, and alert on a failed or missing backup | **Accepted** — closes 0049's "logged, not alerted" (0049 not edited) |
| [0054](0054-typo-tolerant-search.md) | Tolerate typos in actor search, only when nothing matches exactly | **Accepted** — extends 0050 (not edited) |
| [0055](0055-trending-favours-recent-and-unusual-news.md) | Score trending by recent news, relative to each actor's usual amount | **Accepted** — replaces 0051's plain count (0051 not edited) |
| [0056](0056-stable-article-time-and-tie-safe-paging.md) | Keep each article's first stored time, and page news by (publishedAt, newsId) | **Accepted** — makes 0009's convergence hold for re-published articles; amends 0036, 0043 and 0051 (not edited) |

### Proposed — not implemented

| ADR | Title | Status | Supersedes |
|---|---|---|---|
| [0018](0018-migrate-to-structured-streaming.md) | Migrate to Spark 3.5 Structured Streaming | Superseded by [0026](0026-replace-spark-with-plain-kafka-consumers.md) | 0006, 0007, 0010 |
| [0019](0019-avro-and-schema-registry.md) | Adopt Avro and a Schema Registry | Proposed (lower priority — see 0026's Notes) | 0005 |
| [0020](0020-dead-letter-topic.md) | Add a dead-letter topic | Proposed | — |
| [0021](0021-docker-compose-local-environment.md) | Containerise the stack with Docker Compose | Proposed | — |
| [0022](0022-read-api-over-cassandra.md) | Expose a read API over Cassandra | Proposed | — |
| [0023](0023-observability-stack.md) | Adopt Prometheus and Grafana for observability | Proposed | — |
| [0024](0024-parent-pom-and-shared-module.md) | Introduce a parent POM and a shared module | Proposed — unblocked by 0026 | 0016 |
| [0025](0025-llm-news-enrichment-agent.md) | Add an LLM-based news enrichment agent (async, cache-gated) | Superseded by [0028](0028-general-news-api-with-inline-relevance-agent.md) | 0015 |
| [0027](0027-tmdb-as-sole-data-provider.md) | TMDB as the sole external metadata provider | Proposed | 0011, 0012 |
| [0028](0028-general-news-api-with-inline-relevance-agent.md) | General news API + inline relevance/enrichment agent | Proposed | 0015, 0025 |
| [0030](0030-datastax-driver-4-migration.md) | Migrate to the DataStax Java Driver 4.x | Proposed — not urgent | — |
| [0032](0032-wikidata-actor-index.md) | Build the actor index and birthdays from Wikidata | Proposed | 0027 (as actor/birthday source), 0011, 0012 |
| [0033](0033-news-first-rss-ingestion.md) | Ingest news continuously from RSS feeds and match actors locally | Proposed | 0014, 0015, 0028 (per-actor search; LLM deferred) |
| [0038](0038-llm-article-enrichment.md) | Enrich matched articles with one structured Claude call | Proposed | — (deferred step of 0033/0036; replaces 0028's enrichment design) |

---

## Writing a new one

1. Copy [`0000-template.md`](0000-template.md) to `NNNN-short-kebab-title.md`, taking the
   next free number. Numbers are never reused.
2. Fill in **Context** with the forces, not the solution. If the context does not make the
   decision feel almost inevitable, the context is incomplete.
3. Record consequences honestly — including the ones you dislike. An ADR whose
   consequences are all positive is marketing, not engineering.
4. Add a row to the index above.
5. If it replaces an existing record, set that record's status to
   `Superseded by ADR-NNNN` and link both ways. **Do not delete or rewrite the old one.**

## When a decision needs an ADR

Write one when the decision is expensive to reverse, when it constrains future choices,
or when the next person will ask "why on earth is it done this way?".

Skip it for choices that are cheap to change and locally scoped — a library version bump,
a naming convention, a refactor that preserves behaviour.