# ADR-0007: Consume Kafka via the direct stream, not a receiver

- **Status:** Accepted
- **Date:** 2026-09-27 (retrospective — decision made during initial development)
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0006](0006-spark-streaming-dstream-api.md), [ADR-0009](0009-at-least-once-with-idempotent-upserts.md), [ADR-0018](0018-migrate-to-structured-streaming.md) (proposed replacement)

## Context

Spark 1.6's Kafka integration offers two genuinely different approaches, and the choice
determines the pipeline's delivery semantics.

**Receiver-based** (`KafkaUtils.createStream`): long-running receiver tasks consume via
Kafka's high-level consumer, store records in executor memory, and replicate them. Offsets
are committed to ZooKeeper by the high-level consumer. Surviving a failure without loss
requires enabling a write-ahead log, which writes every record to HDFS *before* processing
— so every record is durably written twice, once by Kafka and once by the WAL.

**Direct** (`KafkaUtils.createDirectStream`): no receivers. At each batch boundary the
driver queries Kafka for the current offset ranges, and each Spark partition reads its
assigned range directly from the broker using the `SimpleConsumer` API. Offsets live in the
RDD, not in ZooKeeper.

Relevant constraints:

- There is **no HDFS** in this deployment, and adding one to host a WAL for a pipeline
  processing a few dozen records a day is absurd.
- Spark runs `local[*]` — a single JVM. A receiver occupies a core permanently for as long
  as the application runs; with a small `local[*]` allocation that is a meaningful fraction
  of available parallelism spent on doing nothing but waiting.
- Correctness rests on idempotent upserts
  ([ADR-0009](0009-at-least-once-with-idempotent-upserts.md)), so the design already
  tolerates reprocessing. It does not need a WAL to avoid duplicates; it needs to not lose
  data.

## Decision

Use `KafkaUtils.createDirectStream` in both consumers, configured with only
`metadata.broker.list`:

```java
Map<String, String> kafkaParams = new HashMap<>();
kafkaParams.put("metadata.broker.list", BROKER);

JavaPairInputDStream<String, String> stream = KafkaUtils.createDirectStream(
        ssc, String.class, String.class,
        StringDecoder.class, StringDecoder.class,
        kafkaParams, Collections.singleton(TOPIC));
```

`ssc.checkpoint(dir)` is called for DStream lineage checkpointing.

## Consequences

### Positive

- **No write-ahead log, so no HDFS dependency.** Kafka is already a durable, replayable
  log; the WAL would duplicate that guarantee at real cost.
- **Kafka partitions map 1:1 to Spark partitions.** Read parallelism scales with the topic
  and needs no `union` of multiple receiver streams. Once
  [ADR-0010](0010-driver-side-cassandra-writes.md) is fixed, this is the property that
  makes horizontal scaling a config change.
- **No core reserved for a receiver** — significant under `local[*]`.
- **Batch retries re-read from Kafka**, so a failed batch reprocesses the exact same offset
  range. Combined with idempotent upserts, that gives clean at-least-once semantics
  *while the application is running*.
- Offsets are visible in the RDD (`HasOffsetRanges`), making manual offset management
  possible — the intended path for closing the restart gap without migrating Spark.

### Negative

- **Offsets are not committed anywhere.** The Kafka 0.8 direct stream does not update
  ZooKeeper, so external tooling (`kafka-consumer-groups.sh`, lag dashboards) reports
  nothing. Consumer lag is not observable.
- **The restart gap.** This is the important one. `ssc.checkpoint(dir)` is called, but the
  contexts are built with `new JavaStreamingContext(...)` rather than
  `JavaStreamingContext.getOrCreate(checkpointDir, factory)`. Checkpointed offsets are
  written and never read back. With no `auto.offset.reset` set, the Kafka 0.8 direct stream
  defaults to the **largest** offset, so a restarted consumer resumes at the tail and
  **skips every record produced while it was down**. Recovery loses data rather than
  duplicating it — the opposite of what the idempotent-upsert design is built to absorb.
- **Both consumers resolve `spark.checkpoint.dir` to the same `/tmp/spark-checkpoint`.**
  Their differing in-code defaults are shadowed by the single key in
  `config.properties`. Two streaming contexts sharing one checkpoint directory is
  unsupported. See [architecture §12](../architecture.md#12-known-limitations).
- Uses the deprecated Kafka `SimpleConsumer` protocol, inherited from
  [ADR-0006](0006-spark-streaming-dstream-api.md).

### Neutral

- Checkpointing is still required for DStream lineage in stateful operations; calling it is
  not wasted, it is just not doing the job a reader would assume.
- Rate limiting (`spark.streaming.kafka.maxRatePerPartition`) is available but not
  configured, so a large backlog is consumed in one unbounded batch — which interacts badly
  with [ADR-0010](0010-driver-side-cassandra-writes.md)'s `collect()`.

## Alternatives considered

### Receiver-based stream with WAL enabled

The only 1.6-era way to get at-least-once without manual offset handling. Rejected:
requires HDFS, writes every record twice, permanently consumes a core per receiver, and
offers worse read parallelism. All cost, and the guarantee it buys is one the upsert model
already provides.

### Receiver-based without WAL

Rejected outright — data in receiver memory is lost on failure, with no replay path. Worse
than the direct stream on every axis including the restart gap.

### Direct stream with `getOrCreate` and offset recovery

**This is the fix, not an alternative.** Using
`JavaStreamingContext.getOrCreate(CHECKPOINT_DIR, factory)` plus per-consumer checkpoint
directories would close the restart gap inside the current Spark version. It is not
implemented. It is the cheapest correctness win available and does not require
[ADR-0018](0018-migrate-to-structured-streaming.md).

### Direct stream committing offsets to Cassandra alongside the write

Strongest option in this architecture: store the offset range in the same Cassandra write
that persists the batch, giving effectively-once recovery. Rejected as over-engineering
for the current volume, and it interacts awkwardly with driver-side `collect()` writes.

## Verification

- Both consumers call `KafkaUtils.createDirectStream` with `metadata.broker.list` only,
  and no `auto.offset.reset`.
- Both call `new JavaStreamingContext(...)`, **not** `getOrCreate(...)`.
- `spark-processor/src/main/resources/config.properties` has a single
  `spark.checkpoint.dir=/tmp/spark-checkpoint`.