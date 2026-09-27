# ADR-0006: Pin Spark 1.6.2 / Scala 2.10 and the DStream API

- **Status:** Accepted
- **Date:** 2026-09-27 (retrospective — decision made during initial development)
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0007](0007-kafka-direct-stream.md), [ADR-0010](0010-driver-side-cassandra-writes.md), [ADR-0018](0018-migrate-to-structured-streaming.md) (proposed replacement)

## Context

The processing layer needs a stream engine. Spark is chosen for the reasons in
[architecture §1.3](../architecture.md#13-why-these-components) — the enrichment step is
headed towards per-record NLP, windowed trend aggregation, and joins against reference
tables, all of which want a partitioned execution model.

The version choice is where the constraint bites. `spark-processor` depends on:

```xml
spark-core_2.10        1.6.2
spark-streaming_2.10   1.6.2
spark-streaming-kafka_2.10  1.6.2
kafka_2.10             0.8.2.1
```

That chain is rigid. `spark-streaming-kafka_2.10:1.6.2` — the artifact providing
`KafkaUtils.createDirectStream` for the DStream API — is compiled against Scala 2.10 and
the Kafka 0.8 `SimpleConsumer` protocol. Scala's binary incompatibility across minor
versions means `_2.10` artifacts cannot be mixed with `_2.11` or `_2.12`; the suffix
propagates to every Spark artifact in the graph. So the Kafka integration module pins the
Scala version, which pins Spark core, which pins the streaming API to DStreams — Structured
Streaming does not exist before Spark 2.0.

Two further facts shaped this:

- The reference material and course/tutorial ecosystem for Java Spark Streaming at the
  time this was written was overwhelmingly 1.6-era DStream examples. Working from
   material that matched the API in hand was worth real time.
- Spark 1.6 predates the JDK 9 module system and does not run on modern JDKs. Java 8 is
  therefore not a preference here — it is a consequence.

The producer module, having no Spark dependency, is free and uses `kafka-clients:3.7.0`.
The result is a **deliberate version split across modules**: a 3.7.0 producer and a 0.8.2.1
consumer against one broker, held together by Kafka's wire-protocol back-compatibility.

## Decision

Pin the processing module to **Spark 1.6.2 / Scala 2.10 / Kafka 0.8.2.1**, and use the
**DStream** API (`JavaStreamingContext`, `JavaPairInputDStream`, `foreachRDD`) with a
20-second batch interval.

Accept the cross-module Kafka client split rather than dragging the producer back to 0.8.
`slf4j-simple` is used in this module instead of Logback, because Spark 1.6 ships its own
`slf4j-log4j12` binding and two bindings on the classpath is a runtime warning and a
coin-flip over which one wins.

## Consequences

### Positive

- The Kafka direct-stream integration works out of the box with no dependency archaeology
  ([ADR-0007](0007-kafka-direct-stream.md)).
- A coherent, internally consistent dependency set — every Spark artifact at one version
  and one Scala suffix, which is more than many Spark projects manage.
- The producer keeps a modern, supported, actively patched Kafka client. The old client is
  quarantined in one module.
- `foreachRDD` gives direct, explicit control over the write path, which is what makes
  [ADR-0010](0010-driver-side-cassandra-writes.md) possible at all.

### Negative

- **Spark 1.6.2 was released in 2016 and is long end-of-life.** No security patches. This
  is the most serious piece of debt in the repository.
- **Cannot run on a modern JDK**, which pins the whole processing module to Java 8 and
  blocks any dependency requiring newer bytecode.
- **No Structured Streaming**, therefore: no `DataFrame`/`Dataset` API for streams, no
  event-time windowing, no watermarking, no built-in exactly-once sinks, and no
  `from_avro` — which is what blocks [ADR-0019](0019-avro-and-schema-registry.md).
- **Cannot be submitted to a current Spark cluster.** `local[*]` is not a choice here, it
  is the only option, which blocks the scaling path at
  [architecture §9.2](../architecture.md#92-scaling-path-in-dependency-order) step 3.
- **Kafka 0.8 client means no consumer-group offset management**, which is the root cause
  of the restart-gap in [architecture §7.2](../architecture.md#72-where-the-guarantee-breaks-restart).
- Two Kafka client generations in one repository is genuinely confusing to a reader and
  relies on broker back-compatibility that a future broker upgrade could withdraw.

### Neutral

- Logging differs by module (Logback vs `slf4j-simple`) for a real technical reason, not by
  accident.
- The 20-second batch interval is configuration (`spark.batch.duration.ms`), not a
  consequence of the version.
- Migration is a rewrite of both consumers, not a version bump — the DStream and
  Structured Streaming APIs share almost nothing.

## Alternatives considered

### Spark 2.4 / Scala 2.11, DStreams with `spark-streaming-kafka-0-10`

The pragmatic middle path: keeps the DStream mental model, gains the new Kafka consumer
with real offset management, and runs on a modern-ish cluster. In hindsight this was the
better call and the rejection was weak — it was passed over mainly because the available
reference material was 1.6-shaped.

### Spark 3.x Structured Streaming from the start

Where the system should end up ([ADR-0018](0018-migrate-to-structured-streaming.md)).
Rejected at the time as a larger conceptual jump — sinks, triggers, checkpoint semantics
and `foreachBatch` all differ — while the Cassandra write path was still being worked out.

### Plain `KafkaConsumer` loop, no Spark

Honestly sufficient for current volume, and it would have avoided every consequence above.
Rejected because it forecloses the partitioned execution the enrichment roadmap needs, and
retrofitting a distributed engine later means rewriting the consumers anyway — the same
rewrite cost, just deferred.

### Flink

Better streaming semantics than Spark 1.6 on every axis that matters here. Rejected on
team familiarity, and because the Cassandra and Kafka integration story required learning
a second unfamiliar stack at the same time.

## Verification

- `spark-processor/pom.xml` — all four `_2.10` / `1.6.2` / `0.8.2.1` coordinates.
- `kafka-producer/pom.xml` — `kafka-clients:3.7.0`, no Spark.
- Both consumers construct `new JavaStreamingContext(conf, new Duration(BATCH_DURATION))`.
- `maven.compiler.source` / `target` = `1.8` in both modules.

## Notes

This record exists mainly so the version pin is read as a constraint chain rather than
neglect. The chain is:
`spark-streaming-kafka_2.10:1.6.2` → Scala 2.10 → Spark 1.6 → DStreams → Java 8 → `local[*]`.
Breaking it at any point requires breaking it at the first.