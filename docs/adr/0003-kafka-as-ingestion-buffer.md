# ADR-0003: Use Kafka as the ingestion buffer between API and processing

- **Status:** Accepted
- **Date:** 2026-09-27 (retrospective — decision made during initial development)
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0002](0002-kappa-architecture.md), [ADR-0004](0004-topic-per-entity-keyed-by-id.md), [ADR-0009](0009-at-least-once-with-idempotent-upserts.md)

## Context

Data has to get from a metered HTTP API into Cassandra, with a CPU-bound enrichment step
(tag extraction) in between. The naive shape is one process doing all three: fetch,
enrich, write.

That shape has a specific, fatal property in this domain: **the fetch is the expensive,
non-repeatable step, and it is coupled to the two steps most likely to fail.**

| Step | Failure likelihood | Cost of retry |
|---|---|---|
| Fetch from API | Medium (quota, network) | **API quota — real money, and the news feed may have moved on** |
| Enrich (parse, tokenise, rank) | High — it is the code most under active change | Free |
| Write to Cassandra | Medium (node down, timeout) | Free |

Coupling them means a bug in the tag extractor or a Cassandra restart forces a re-fetch of
data that was already successfully paid for. And a re-fetch may not even return the same
records: `/actors/get-all-news` returns what is currently published, so a retry an hour
later can come back with a different set.

There is a second, quieter requirement. `NewsProducer` runs a 1-second scheduling loop
that must stay responsive to the wall clock
([ADR-0014](0014-wall-clock-news-replay-scheduler.md)). If that thread also had to parse
article bodies and block on Cassandra writes, it would drift and miss its emission
minutes. The producer needs a non-blocking place to hand work off.

## Decision

Place **Apache Kafka** between ingestion and processing. The producer's only durable
responsibility is `fetch → serialise → produce`; all enrichment and persistence happen in
separate consumer processes reading from the log.

- `kafka-clients` 3.7.0 on the producer side
- `acks=all`, `retries=3` — a record is acknowledged only once replicated to all in-sync
  replicas
- Asynchronous `send()` with a callback, so the scheduler thread never blocks on the broker
- One shared `KafkaProducer` instance for the process, created in `NewsProducer.run()` and
  passed into `ActorProducer`
- `flush()` + `close()` in a `finally` block, driven by a JVM shutdown hook in
  `ProducerApplication`

## Consequences

### Positive

- **A fetched record is paid for once.** Any downstream failure is recovered by replaying
  the log, never by re-calling the API.
- **Independent failure and deployment.** Consumers can crash, be rewritten, or be
  restarted mid-development without touching ingestion.
- **Fan-out is free.** A second consumer — a search indexer, an alerting job, the
  dead-letter handler in [ADR-0020](0020-dead-letter-topic.md) — reads the same records
  with no additional API cost. This is the property that makes the whole design worth its
  complexity.
- **Natural back-pressure.** The 20-second Spark batch interval is decoupled from the
  1-second producer tick; the log absorbs the mismatch.
- `acks=all` plus async callbacks give durability without stalling the scheduler.

### Negative

- **A broker to run and operate.** Kafka plus ZooKeeper is, by component count, the
  heaviest thing in the stack, and at current volume it is carrying a load a single
  in-process queue would handle.
- **Replay is bounded by retention** — inherited directly from
  [ADR-0002](0002-kappa-architecture.md).
- **`retries=3` without `enable.idempotence=true` can duplicate records.** A retried send
  whose original actually succeeded produces two copies. Tolerable only because writes are
  idempotent upserts ([ADR-0009](0009-at-least-once-with-idempotent-upserts.md)).
- **Async send makes failures non-fatal and easy to miss.** The callback logs an error and
  the loop continues. After `retries=3` the record is silently dropped — there is no
  producer-side dead-letter path.
- End-to-end latency gains a hop plus the consumer's batch interval (≈20 s).

### Neutral

- Topics must exist before the producer runs; auto-creation is not relied upon. Creation
  commands are in the README.
- A single broker means `acks=all` is equivalent to `acks=1` — the durability guarantee is
  only as strong as the replication factor behind it.

## Alternatives considered

### Direct HTTP → Cassandra in one process

Simplest, and adequate for today's throughput. Rejected on the coupling argument above:
it makes an enrichment bug cost API quota. Given that enrichment is the part still being
developed, that is exactly the wrong thing to make expensive.

### An in-memory queue between threads in one JVM

Decouples the scheduler from the writers and removes the broker entirely. Rejected because
the queue is lost on crash — precisely the scenario the decoupling exists to survive — and
because it forecloses fan-out to independent consumers.

### RabbitMQ or another classic broker

Would provide the decoupling. Rejected because the semantics are wrong for this use case:
consumption is destructive, so there is no replay, and no second consumer group can read
the same history. Replay is the entire point.

### Write raw API responses to files, process them separately

A poor man's log. Rejected as a hand-rolled Kafka with no ordering guarantees, no
partitioning, no offset tracking, and no consumer-group coordination.

## Verification

- `ActorProducer.createProducer()` — `acks`, `retries`, serializers.
- `NewsProducer.run()` — one producer instance, async `send()` with callback,
  `flush()`/`close()` in `finally`.
- `ProducerApplication` — shutdown hook wiring.
- `kafka-producer/pom.xml` declares `kafka-clients:3.7.0`.

## Notes

**Applied 2026-09-28:** `enable.idempotence=true` is now set in `ActorProducer.createProducer()`,
removing the duplicate-on-retry consequence described above.