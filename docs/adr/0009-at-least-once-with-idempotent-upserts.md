# ADR-0009: At-least-once delivery with idempotent upserts

- **Status:** Accepted
- **Date:** 2026-09-27 (retrospective — decision made during initial development)
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0003](0003-kafka-as-ingestion-buffer.md), [ADR-0007](0007-kafka-direct-stream.md), [ADR-0008](0008-cassandra-query-first-data-model.md), [ADR-0020](0020-dead-letter-topic.md)

## Context

Every hop in the pipeline can fail and be retried, and each retry can produce a duplicate:

| Hop | Duplicate mechanism |
|---|---|
| API → producer | A retried fetch returns the same article again |
| Producer → Kafka | `retries=3` without idempotence: a retried send whose original succeeded writes twice |
| Kafka → Spark | A failed batch re-reads the same offset range |
| Producer restart mid-day | `buildNewsMap()` re-indexes today's articles and re-emits minutes already emitted |

The classical response is to build exactly-once: transactional producers, offset commits
atomic with the sink write, deduplication state. All of that is real machinery with real
operational weight — and on Spark 1.6 / Kafka 0.8
([ADR-0006](0006-spark-streaming-dstream-api.md)) most of it is not even available.

But there is a structural property of this domain that makes it unnecessary. Every record
carries an **externally assigned, immutable, globally unique identifier** — IMDb's `nm…`
for people, `rn…`-style IDs for news articles — and every write is a **complete row**, not
a delta. There are no counters, no accumulators, no `SET x = x + 1`. So writing the same
record twice produces a byte-identical row.

Exactly-once is expensive machinery for making a non-idempotent operation safe. When the
operation is already idempotent, it buys nothing.

## Decision

Target **at-least-once delivery**, and make it correct by ensuring **every write is an
idempotent, full-row upsert keyed by the record's natural identifier**.

Concretely:

- Producer: `acks=all`, `retries=3`, async send with error callback.
- Consumer: direct stream, batch retries re-read the same offset range.
- Sink: `INSERT INTO … VALUES (?,…)` on the primary key. In Cassandra an `INSERT` on an
  existing key *is* an upsert — no `ON CONFLICT` clause, no read-before-write, no
  constraint violation.
- **No deduplication state anywhere.** It is not needed, and the absence is the point.

The invariant to preserve: *any record may be processed any number of times; the resulting
row must be identical.*

## Consequences

### Positive

- **Replays are free and always safe.** Resetting offsets to reprocess a day of news
  requires no cleanup, no truncate, no dedup pass. This is what makes the Kappa replay
  strategy ([ADR-0002](0002-kappa-architecture.md)) actually usable rather than theoretical.
- **No coordination, no transactions, no dedup store.** Nothing to tune, nothing to grow
  unboundedly, nothing to operate.
- **Cassandra's last-write-wins conflict resolution becomes an asset rather than a hazard.**
  Two concurrent writers of the same record converge.
- Works within Spark 1.6 / Kafka 0.8 constraints, where exactly-once is largely
  unavailable.

### Negative

- **The invariant is implicit and unenforced.** Nothing in the build or the code prevents a
  future non-idempotent write. A counter column, a list append (`common_words` as a
  `list<text>` with `+=`), or a lightweight transaction would silently break the whole
  correctness argument. This is the load-bearing risk of the decision and it deserves a
  test.
- **Derived fields must be deterministic.** `processBody()` recomputes tags on every
  replay; if the stopword list or the algorithm changes
  ([ADR-0015](0015-frequency-based-tag-extraction.md)), a replay produces *different*
  tags than the original run. The row is still consistent, but it is no longer reproducible
  — the idempotence is only as stable as the transformation.
- **At-least-once was chosen; at-most-once is what restarts deliver.** The consumers resume
  at the latest offset and skip records produced while down — see
  [ADR-0007](0007-kafka-direct-stream.md) and
  [architecture §7.2](../architecture.md#72-where-the-guarantee-breaks-restart). The
  idempotent-upsert design absorbs *duplicates*, which restart recovery does not produce.
  It has no answer for *gaps*. **The guarantee this ADR assumes does not hold across a
  restart**, and closing that is the highest-value fix in the system.
- **A record dropped by the per-record `catch` is lost, not retried.** At-least-once
  presumes failure leads to retry; here a parse failure leads to a log line
  ([ADR-0020](0020-dead-letter-topic.md)).
- Duplicate work is real, if cheap: re-tokenising an article body on replay costs CPU.

### Neutral

- `enable.idempotence=true` on the producer would remove one duplicate source at no cost.
  It is not set, and under this design it is an optimisation rather than a correctness fix.
- No dedup means duplicate *counts* are unobservable. Fine, since duplicates are harmless
  by construction.

## Alternatives considered

### Exactly-once via Kafka transactions plus a transactional sink

The textbook answer. Unavailable: Kafka transactions need broker 0.11+ and a modern client,
and the consumer runs the 0.8 `SimpleConsumer`. Cassandra has no multi-row transactions
regardless, so the sink half cannot participate.

### Effectively-once: store offsets in Cassandra atomically with the batch write

Achievable within the current stack, and the strongest available option — write the offset
range into a `processed_offsets` table as part of the same batch. Rejected as
over-engineering for the volume, and it conflicts with driver-side `collect()` writes
([ADR-0010](0010-driver-side-cassandra-writes.md)) which are not atomic per batch anyway.
Worth reconsidering alongside [ADR-0018](0018-migrate-to-structured-streaming.md).

### Explicit deduplication table keyed by record ID

Would make at-least-once observable and let non-idempotent writes be added safely. Rejected
as redundant: the primary key *is* the dedup key. Adding a table to detect duplicates that
are already harmless is pure cost.

### At-most-once (fire and forget)

Simpler, and closer to what restarts actually deliver today. Rejected as a design target:
losing a fetched record means either losing it permanently or paying API quota to re-fetch.

## Verification

- `ActorProducer.createProducer()` — `acks=all`, `retries=3`, no `enable.idempotence`.
- Insert statements in `ActorStreamConsumer`, `NewsStreamConsumer`, `CsvDataLoader` — plain
  `INSERT` on the primary key, no conditional clauses, no `IF NOT EXISTS`.
- No dedup table in `TableCreator`; no `SELECT` before any `INSERT` anywhere.
- No counter or collection columns in the schema.

## Notes

If this invariant is ever formalised as a test, the assertion is: process the same Kafka
record twice and assert the resulting row is unchanged, including `common_words`.