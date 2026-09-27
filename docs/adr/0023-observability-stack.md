# ADR-0023: Adopt Prometheus and Grafana for observability

- **Status:** Proposed — **not implemented**
- **Date:** 2026-09-27
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0020](0020-dead-letter-topic.md), [ADR-0011](0011-api-key-pool-rotation.md), [ADR-0021](0021-docker-compose-local-environment.md), [ADR-0022](0022-read-api-over-cassandra.md)

## Context

The system's only observability is SLF4J logging to stdout in three separate terminals. Every
significant failure mode is therefore either invisible or indistinguishable from normal
operation:

| What is happening | What an operator sees |
|---|---|
| All API keys exhausted ([ADR-0011](0011-api-key-pool-rotation.md)) | `log.error`, then nothing — identical to "no news today" |
| Consumer down, records skipped ([ADR-0007](0007-kafka-direct-stream.md)) | Nothing at all |
| Records dropped by the per-record `catch` | `log.error` per record in a scrolling terminal |
| Cassandra write timeouts | `log.error` per record |
| Consumer lag growing | Nothing — Kafka 0.8 direct stream commits no offsets, so `kafka-consumer-groups.sh` reports nothing |
| Batch duration exceeding the 20 s interval | Spark UI only, if someone is looking |

The pattern is that **a dead pipeline and an idle pipeline look identical**. The producer emits
records only when the wall clock matches an article's publication minute
([ADR-0014](0014-wall-clock-news-replay-scheduler.md)), so long silences are *normal*. Nothing
distinguishes "no news scheduled for this minute" from "quota exhausted three hours ago".

Two proposed decisions depend on this directly. [ADR-0020](0020-dead-letter-topic.md) states
plainly that a dead-letter topic nobody watches converts silent loss into silent loss with extra
steps — **the alert is the deliverable, not the topic**. And
[ADR-0022](0022-read-api-over-cassandra.md) needs a parse-failure metric to make upstream format
drift detectable.

## Decision

Adopt **Prometheus for metrics collection and Grafana for dashboards**, with JMX exporters for
the infrastructure and application-level instrumentation for what the exporters cannot see.

**Infrastructure metrics** — via `jmx_prometheus_javaagent` attached to each JVM:

| Target | Key metrics |
|---|---|
| Kafka broker | Messages in/out per topic, under-replicated partitions, request latency |
| Cassandra | Write/read latency percentiles, timeouts, dropped mutations, pending compactions |
| Spark | `spark.metrics.conf` with the Prometheus servlet sink: batch duration, scheduling delay, records per batch |

**Application metrics** — the ones that actually answer the questions above. Micrometer in the
producer and API; a Prometheus servlet in the consumers:

```
imdb_api_requests_total{endpoint,outcome}         # outcome = success|rate_limited|failed
imdb_api_key_rotations_total
imdb_api_keys_exhausted                           # gauge, 1 = all keys dead
imdb_news_scheduled_total{actor}                  # articles indexed for today
imdb_news_emitted_total
imdb_producer_send_failures_total
imdb_records_processed_total{consumer}
imdb_records_dropped_total{consumer,reason}       # the currently-invisible loss
imdb_cassandra_write_duration_seconds{table}      # histogram
imdb_batch_records{consumer}                      # histogram — collect() size
imdb_dlq_published_total{original_topic,failure_type}
imdb_dto_parse_failures_total{field}              # ADR-0022
```

**Alerts** — few, and each corresponding to a real failure mode:

| Alert | Condition | Why |
|---|---|---|
| `AllApiKeysExhausted` | `imdb_api_keys_exhausted == 1` for 5 m | Ingestion has stopped |
| `RecordsBeingDropped` | `rate(imdb_records_dropped_total[5m]) > 0` | Silent data loss |
| `DeadLetterActivity` | `rate(imdb_dlq_published_total[5m]) > 0` | [ADR-0020](0020-dead-letter-topic.md)'s deliverable |
| `ConsumerStalled` | no `imdb_records_processed_total` increase for 1 h while `imdb_news_emitted_total` rose | Distinguishes dead from idle |
| `BatchOverrun` | Spark batch duration > interval for 3 batches | Backlog forming |
| `CassandraWriteLatencyHigh` | p99 > 500 ms for 10 m | Sink degrading |

`ConsumerStalled` is the important one: it compares *produced* against *processed*, which is the
only way to tell a dead consumer from a quiet day given that consumer lag is unobservable.

**Deployment:** additional services in `docker-compose.yml`
([ADR-0021](0021-docker-compose-local-environment.md)) — `prometheus`, `grafana`,
`cassandra-exporter`, `kafka-exporter` — with dashboards provisioned as committed JSON so they
are versioned rather than hand-built.

## Consequences

### Positive

- **"Dead" becomes distinguishable from "idle"**, which is the core problem and is not solvable
  with logs.
- **Silent data loss becomes an alert.** `imdb_records_dropped_total` makes visible what the
  per-record `catch` currently hides, and it is the prerequisite that makes
  [ADR-0020](0020-dead-letter-topic.md) worth implementing.
- **Quota exhaustion becomes detectable within minutes** rather than whenever someone notices
  Cassandra stopped growing — the operational half of
  [ADR-0011](0011-api-key-pool-rotation.md).
- **Consumer lag becomes observable** despite the Kafka 0.8 direct stream committing no offsets,
  by comparing produced and processed counters. This works around
  [ADR-0007](0007-kafka-direct-stream.md) rather than requiring the migration.
- **Batch-size histograms would have caught the unbounded-`collect()` risk**
  ([ADR-0010](0010-driver-side-cassandra-writes.md)) before it caused an OOM.
- **Upstream format drift becomes measurable** via parse-failure counters — the only detector
  the all-`text` model has ([ADR-0008](0008-cassandra-query-first-data-model.md)).
- Dashboards as committed JSON are reviewable and reproducible.

### Negative

- **Two more services to run**, plus a JMX agent on every JVM. On a laptop already running
  Kafka, ZooKeeper, Cassandra and three applications, Prometheus and Grafana add real memory
  pressure.
- **Instrumentation touches every module.** Counters must be incremented at each call site,
  including inside the per-record `catch` blocks — the code most likely to be rewritten by
  [ADR-0018](0018-migrate-to-structured-streaming.md). Instrumenting before that migration means
  redoing part of it.
- **A metrics endpoint in each consumer** means an HTTP server inside a Spark application:
  another port, another lifecycle, and under `local[*]` a port collision between the two
  consumers unless configured apart.
- **Spark 1.6's metrics system predates the Prometheus sink.** It supports Graphite, CSV and
  JMX, so Prometheus requires the JMX exporter route rather than a native sink — more moving
  parts for less detail than Spark 3.x would give.
- **Micrometer needs a JVM that Spark 1.6's Java 8 constraint makes awkward.** Current Micrometer
  requires Java 8 at minimum but is tested against newer; the consumers may need the plain
  `simpleclient` instead, so two instrumentation libraries across modules.
- **Alert thresholds are guesses.** With no baseline, `p99 > 500 ms` and `> 0 drops` are
  invented numbers. Early alerts will be noisy or silent, and tuning needs data that does not
  exist yet.
- **No log aggregation in this proposal.** Metrics say *that* something broke; the logs saying
  *what* are still in three terminals. Loki or similar is a separate decision.
- **Observability for a system with no users** is arguably premature — it is being added for
  demonstration and for development feedback rather than for operations.

### Neutral

- Metrics only; tracing is deliberately out of scope. With two hops and no fan-out, distributed
  tracing would add instrumentation weight for little insight — worth revisiting if
  [ADR-0022](0022-read-api-over-cassandra.md) lands and request paths multiply.
- Grafana needs no persistence if dashboards are provisioned from files.
- `/actuator/prometheus` comes free with [ADR-0022](0022-read-api-over-cassandra.md).

## Alternatives considered

### Structured JSON logging plus log aggregation (Loki, ELK)

Logs already exist, so this is incremental: make them structured, ship them, alert on patterns.
Rejected as the primary mechanism — counting log lines to derive a rate is fragile, and the
`ConsumerStalled` condition is a comparison of two rates over time, which is a metrics query,
not a log query. **Complementary, and worth doing**: metrics for alerting, logs for diagnosis.

### Spark UI and JMX only, no Prometheus

Both are already available with zero setup. Rejected: Spark's UI is per-application, dies with
the process, keeps no history, and shows nothing about the producer or the API. JMX needs a tool
attached and answers no question about trends.

### A single health-check endpoint per component

Much cheaper — an HTTP endpoint reporting "last successful record at T". Would catch the worst
failure modes (stalled consumer, exhausted keys) for a fraction of the effort. **The right first
step**, and rejected only as the end state: no history, no percentiles, no batch-size
distribution.

### A hosted APM (Datadog, New Relic)

Less to operate and better out of the box. Rejected on cost and on the external dependency for a
locally-run project.

### Add nothing until the system has users

Defensible — observability for a demo is premature. Rejected because two other proposed
decisions depend on alerting to be worth implementing at all
([ADR-0020](0020-dead-letter-topic.md) explicitly), and because the metrics would themselves
have surfaced bugs already found by code reading.

## Verification (once implemented)

- `prometheus`, `grafana` and the exporters in `docker-compose.yml`; scrape config committed.
- Each module exposes `/metrics` or `/actuator/prometheus`.
- `imdb_records_dropped_total` incremented inside every per-record `catch`.
- Alert rules committed as `prometheus/alerts.yml`.
- Grafana dashboards committed as JSON, provisioned not hand-built.
- **Acceptance test:** stop a consumer while the producer emits, and confirm `ConsumerStalled`
  fires — the failure mode that is currently completely invisible.

## Notes

Sequencing: the cheap health endpoint first; then instrument the producer, which is stable;
defer consumer instrumentation until after
[ADR-0018](0018-migrate-to-structured-streaming.md) so it is not written twice. Do not ship
[ADR-0020](0020-dead-letter-topic.md) without at least `DeadLetterActivity` alerting.