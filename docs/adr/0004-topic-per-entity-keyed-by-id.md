# ADR-0004: One topic per entity type, keyed by entity ID

- **Status:** Accepted
- **Date:** 2026-09-27 (retrospective — decision made during initial development)
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0003](0003-kafka-as-ingestion-buffer.md), [ADR-0017](0017-one-spark-application-per-topic.md), [ADR-0005](0005-json-wire-format.md)

## Context

Two kinds of event flow through the pipeline, and they have almost nothing in common:

| | Actor events | News events |
|---|---|---|
| Volume | ≤ 6 per day | Tens per day, arriving throughout the day |
| Payload size | ~200 bytes | Full article body — kilobytes |
| Processing | JSON → 5 columns → upsert | Tokenise, stopword-filter, rank, upsert |
| Cost per record | Trivial | CPU-bound |
| Target table | `actors` | `newsTable` |
| Retention need | Low — reference data, rarely replayed | Higher — enrichment logic changes often |

Two questions follow. First, do they share a topic? Second, what is the record key?

The keying question matters more than it appears. With a single partition, ordering is
total regardless of key, so keying looks like a no-op today. But partition count is the
first thing that changes when throughput grows
([architecture §9.2](../architecture.md#92-scaling-path-in-dependency-order)), and the
key is what determines whether that change is safe. An unkeyed topic distributes
round-robin, so two updates to the same actor can land on different partitions and be
processed out of order. Retrofitting a key onto a live topic means republishing history to
repartition it.

So the key must be chosen now, for a partition count that does not exist yet.

## Decision

**Two topics, one per entity type, every record keyed by the entity's IMDb identifier.**

| Topic | Producer | Consumer | Key | Value |
|---|---|---|---|---|
| `ActorTopic` | `ActorProducer` | `ActorStreamConsumer` | `idActor` (`nm…`) | Actor JSON |
| `NewsTopic` | `NewsProducer` | `NewsStreamConsumer` | news `id` | News JSON |

Topic names are configuration (`kafka.topic.actor`, `kafka.topic.news`), not constants.
Both topics are created with 1 partition and replication factor 1 for local development.

## Consequences

### Positive

- **Per-entity ordering survives repartitioning.** Because the key is set, raising the
  partition count is a broker-side config change: all records for one actor keep hashing
  to one partition and stay ordered relative to each other. This is the decision's whole
  purpose, and it costs nothing today.
- **Independent retention, partitioning and scaling per stream.** News can be given a
  longer retention for enrichment replay and more partitions for CPU parallelism, without
  changing anything about actor events.
- **No type discrimination in consumers.** Each consumer knows exactly one schema, so
  there is no envelope, no type field, no `switch` on record type. This is what keeps
  schemaless JSON ([ADR-0005](0005-json-wire-format.md)) tolerable.
- **Log compaction is available per topic.** `ActorTopic` is a natural compaction
  candidate — keyed by `idActor` with a full-row payload, compaction would retain the
  latest profile per actor indefinitely in bounded space. `NewsTopic` is not, since
  articles are distinct events rather than versions of one entity. Only a per-entity topic
  split makes that distinction expressible.
- A poison record in one stream cannot block the other.

### Negative

- **Two topics to create, configure and monitor** — and creation is manual today, so a
  forgotten topic is a runtime failure.
- **Two consumer processes** ([ADR-0017](0017-one-spark-application-per-topic.md)), with
  the duplicated bootstrap that implies.
- **No cross-entity ordering.** Nothing guarantees an actor's profile is written before
  news referencing them. `newsTable.id_actor` can point at an actor row that does not
  exist yet. Cassandra has no foreign keys, so this surfaces as a dangling reference at
  read time rather than a write failure — readers must tolerate it.
- Adding a third entity type means a third topic and a third consumer; the pattern does
  not amortise.

### Neutral

- News `id` as key is high-cardinality and effectively unique, so `NewsTopic` keying gives
  even distribution but no meaningful ordering grouping. Keying by `id_actor` instead
  would group an actor's articles onto one partition — better for a future
  per-actor windowed aggregation, worse for balance. Worth revisiting if such a job
  appears.
- Single-partition topics make the ordering guarantee stronger than the design requires.
  That is a dev-environment artifact, not a contract.

## Alternatives considered

### One `ImdbEvents` topic with a type field in the envelope

Fewer topics to manage, one consumer, and cross-entity ordering for free. Rejected on
three counts: it forces a discriminated-union envelope onto a schemaless JSON payload;
retention and partitioning can no longer be tuned per stream, so kilobyte article bodies
and 200-byte actor records share one policy; and a poison news record stalls actor
processing. It also makes `ActorTopic` compaction impossible.

### Unkeyed records (round-robin)

Marginally better partition balance. Rejected: it forecloses safe repartitioning, which is
the first scaling step. The cost of keying today is zero; the cost of adding it later is a
full republish.

### A topic per target Cassandra table

Would mean five topics including the seeded reference tables. Rejected — reference data
arrives via one-off CSV bulk load ([ADR-0012](0012-csv-local-cache-tier.md)) and never
flows through Kafka at all.

## Verification

- `ActorProducer.run()` — `new ProducerRecord<>(TOPIC, actor.getId(), …)`.
- `NewsProducer.run()` — `new ProducerRecord<>(TOPIC, news.getId(), …)`.
- `kafka.topic.actor` / `kafka.topic.news` in both modules' `config.properties`.
- README "Start infrastructure" — `kafka-topics.sh --create … --partitions 1`.