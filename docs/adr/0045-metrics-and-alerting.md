# ADR-0045: Measure the pipeline with Micrometer, alert with Prometheus and Alertmanager

- **Status:** Accepted
- **Date:** 2026-10-05
- **Deciders:** Mehdi SAOUDI
- **Implements, with changes:** [ADR-0023](0023-observability-stack.md). ADR-0023 stays as written (Proposed) and is not edited.
- **Related:** [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md), [ADR-0040](0040-end-to-end-checks-in-github-actions.md), [ADR-0041](0041-daily-index-refresh-in-the-producer.md), [ADR-0043](0043-read-api-and-page.md), [ADR-0044](0044-dead-letter-topic.md)

## Context

ADR-0044 keeps every record the pipeline can't process in `DeadLetterTopic`, but nothing
tells anyone a dead letter exists: someone has to open the page. ADR-0020 said it plainly:
**the alert is the deliverable, not the topic**. The same is true of the other failures
that look exactly like a quiet day:

| What is happening | What an operator saw before this ADR |
|---|---|
| A record dead-lettered | A log line, and a red count on the page if someone opens it |
| Cassandra down, a partition paused and retrying | One error log line per retry |
| The daily index refresh gave up after its retries (ADR-0041) | One error log line at 04:00 UTC |
| Every feed failing (network, a format change) | One warning per feed per poll; no news, which also happens on a quiet night |
| A consumer far behind | Nothing |
| A service down | `docker compose ps`, if someone runs it |

ADR-0023 proposed Prometheus and Grafana for the Spark-era system. Much of it no longer
fits:

- **No Spark.** ADR-0026 replaced Spark with plain `KafkaConsumer` loops, so there's no
  Spark metrics system, no batch duration and no `collect()` size to measure, and no Java 8
  constraint that would keep Micrometer out of the consumers.
- **No API keys.** `imdb_api_keys_exhausted` and `AllApiKeysExhausted` measured a provider
  that's gone (ADR-0037).
- **Consumer lag is observable now.** ADR-0023's `ConsumerStalled` compared produced and
  processed counters because the Kafka 0.8 direct stream committed no offsets. The current
  consumers commit, and the Kafka client reports its own lag.
- **No dropped records.** Since ADR-0044, a record is processed, retried or dead-lettered.
  `RecordsBeingDropped` has nothing left to count.
- **JMX exporters for Kafka and Cassandra** are a second agent on every JVM. They would
  measure the infrastructure, not this pipeline, and the questions above are all about the
  pipeline.

## Decision

### Metrics: Micrometer in every service

- **The three pipeline services** (`producer`, `actor-consumer`, `news-matcher`) start
  `MetricsServer` from `imdb-common`. It's a `PrometheusMeterRegistry` with JVM binders
  (memory, GC, threads, CPU, uptime) and an `app` tag, served at `:9404/metrics` by the
  JDK's built-in HTTP server. There's no web framework in these modules, and they don't
  need one. The registry is added to Micrometer's global registry, so the instrumented
  code only calls `Metrics.counter(...)` and doesn't depend on the server.
- **The read API** (Spring Boot, ADR-0043) uses Actuator's `/prometheus`, which includes
  per-endpoint HTTP metrics. Actuator moves to a **separate management port, 8081**, which
  Compose doesn't publish, so the public port serves no metrics. `/health` stays on
  port 8080 too, through a health group with an additional path.
- **Kafka's own client metrics** are bound with Micrometer's `KafkaClientMetrics` on both
  consumers, which gives `records-lag-max`.

The application metrics answer the table above:

| Metric | Labels | Where |
|---|---|---|
| `pipeline_records_processed_total` | `consumer` | `CommitAfterWriteLoop`, after a record's write succeeds |
| `pipeline_records_transient_failures_total` | `consumer` | Each rewind on a transient failure, and each failed dead-letter send |
| `pipeline_records_dead_lettered_total` | `consumer` | Each record sent to `DeadLetterTopic` |
| `pipeline_records_last_processed_seconds` | `consumer` | Gauge: when the last record was processed |
| `pipeline_actors_upserted_total`, `pipeline_actors_removed_total` | | `ActorConsumer` |
| `pipeline_news_articles_total` | `outcome` = `matched` or `unmatched` | `NewsMatcher` |
| `pipeline_news_links_total` | `role` = `subject` or `mentioned` | `NewsMatcher` (ADR-0039) |
| `pipeline_news_namesakes_dropped_total` | | `NewsMatcher` |
| `pipeline_feed_articles_published_total`, `pipeline_feed_failures_total` | `feed` (host name) | `FeedPoller` |
| `pipeline_feed_last_success_seconds` | `feed` | Gauge: last successful read of each feed |
| `pipeline_index_refreshes_total` | `outcome` = `success`, `retry` or `gave_up` | `IndexScheduler` (ADR-0041) |
| `pipeline_index_last_success_seconds` | | Gauge: last successful daily refresh, 0 until the first one |

**Counters an alert depends on are created at 0** when the service starts. A counter
first created at 1 by the event itself appears in Prometheus as a new series, and
`increase()` can't see an increase on the first sample, so the first dead letter would go
unnoticed. This is tested: the CI rule tests and the end-to-end run both begin from 0.

### Alerts: few, each a real failure, each saying what to do

`monitoring/prometheus/alerts.yml`. Every alert has an `action` annotation:

| Alert | Fires when | Severity |
|---|---|---|
| `ServiceDown` | A scrape target is down for 5 minutes | critical |
| `DeadLetterRecorded` | Any dead letter in the last 15 minutes | warning |
| `CassandraWritesFailing` | A consumer has been retrying failed writes for 10 minutes | critical |
| `ConsumerLagHigh` | A consumer is over 1,000 records behind for 30 minutes (a first install catches up 80,000 actors in about 10) | warning |
| `IndexRefreshGaveUp` | The daily refresh gave up after its retries | warning |
| `IndexRefreshStale` | The last successful refresh is over 30 hours old (not before the first one) | warning |
| `FeedFailing` | One feed failed 4 times in 2 hours | info |
| `FeedsSilent` | No feed has been read for an hour | critical |
| `ReadApiErrors` | Over 5% of read API requests fail for 10 minutes | warning |

**Each rule has unit tests** (`alerts_test.yml`, run by `promtool test rules`). Each test
shows the alert firing on its failure and staying quiet on the normal case next to it,
such as a 1-minute blip, a first install's lag, or a producer that hasn't refreshed yet.

### Running it: an optional Compose profile

`prometheus`, `alertmanager` and `grafana` are in `docker-compose.yml` under the profile
`monitoring`, so `docker compose up -d` is unchanged and costs no extra memory. With the
profile, `docker compose --profile monitoring up -d` runs them too. Images are pinned
(`prom/prometheus:v3.15.0`, `prom/alertmanager:v0.34.1`, `grafana/grafana:13.2.3`), and
their UIs are bound to the host's loopback only (9090, 9093, 3000). Grafana's data source
and its **Pipeline overview** dashboard are provisioned from committed files, not built by
hand.

**Alertmanager notifies nobody by default.** Its config has commented Discord, Telegram
and email receivers, which read their secrets from files under the gitignored
`monitoring/alertmanager/secrets/`. Picking a channel is a deployment choice, and a
secret can't be committed.

### Verification in CI

- `ci.yml` gets a `monitoring-config` job. It runs `promtool check config`,
  `promtool test rules` and `amtool check-config` with the same images Compose runs.
- The end-to-end run starts the stack with the monitoring profile, and **stage 10**
  checks that:
  - Prometheus scrapes all 4 application services;
  - every metric an alert rule reads exists in the live stack, so a renamed metric can't
    silently disable its alert (the rule tests only use the names they're given);
  - stage 9's poison record fires `DeadLetterRecorded`, and the alert reaches
    Alertmanager;
  - stage 6's refresh is counted;
  - Grafana serves the provisioned dashboard.

## Consequences

### Positive

- **A dead letter becomes an alert**, which is what ADR-0044 was missing. It's checked end
  to end in CI: a malformed record goes in, an alert comes out at Alertmanager.
- **"Dead" is distinguishable from "idle"** for every part of the pipeline: feeds, the
  daily refresh, the consumers and the read API.
- **Alerts are tested like code.** A threshold change that breaks an alert fails CI, and
  the tests document what each alert ignores.
- **No cost when unused.** The services serve `/metrics` either way (a few MB of heap),
  but Prometheus, Alertmanager and Grafana only run with the profile.

### Negative

- **Three more containers** with the profile, about 300–400 MB together. On a small VPS,
  that's a real share of the memory.
- **No notifications until a receiver is configured.** Until then, alerts are only
  visible in Alertmanager's and Grafana's UIs, which is still "someone has to look".
- **Thresholds are first guesses**, based on what's been measured (about 140 actors/s on
  a first load, feeds polled every 15 minutes, 219 births a day) rather than on weeks of
  history. Expect to tune them.
- **The `feed` label is the feed's host name.** Two feeds from one host would share a
  series. None do today.
- **Cassandra and Kafka themselves aren't measured.** A Cassandra problem shows up as
  `CassandraWritesFailing` from the consumers' side, and a broker problem as
  `ServiceDown` or lag, but there are no compaction or disk metrics.

### Neutral

- Grafana's default admin password is `admin`, overridable with `GRAFANA_ADMIN_PASSWORD`.
  It's on loopback only, like the other UIs.
- No log aggregation. Each alert's `action` says which `docker compose logs` to read.
- The management port is bound to 127.0.0.1 when the read API runs outside a container,
  so a developer's machine doesn't expose it either.

## Alternatives considered

- **ADR-0023's JMX exporters for Kafka and Cassandra.** These are infrastructure metrics,
  not pipeline ones, and they cost another agent per JVM. They can be added later as
  their own scrape jobs, without changing this design.
- **Serving the read API's metrics on its public port** and blocking the path in a
  reverse proxy. That's one forgotten proxy rule from publishing internal metrics. A
  separate, unpublished port can't leak.
- **Grafana alerting instead of Prometheus rules plus Alertmanager.** Grafana's rules are
  stored in its database or as provisioning YAML, and they can't be unit-tested with
  `promtool`. Prometheus rules can be tested in CI, and Alertmanager's grouping and
  inhibition are standard.
- **A hosted service (Grafana Cloud's free tier).** It needs an account and an API key,
  and it sends the metrics to a third party. A self-hosted stack works the same on a
  laptop, in CI and on a server.

## Verification

- `MetricsServerTest`: the `/metrics` endpoint serves Prometheus text with the `app` tag
  and JVM metrics.
- `CommitAfterWriteLoopMetricsTest`: processed, dead-lettered and transient-failure counts,
  and the last-processed gauge, from a `MockConsumer` run.
- `IndexSchedulerMetricsTest`: a retried success counts 1 retry and 1 success, and giving
  up counts once.
- Locally, against the read API's dev server, `/health` answers on 8080 and 8081, and
  `/prometheus` only on 8081 (404 on 8080).
- `promtool test rules alerts_test.yml`: all 9 alerts, with their quiet cases. A rule
  changed to `> 1` fails its test.
- The `monitoring-config` CI job and end-to-end stage 10, as described above.
