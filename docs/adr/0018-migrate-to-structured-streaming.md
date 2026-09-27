# ADR-0018: Migrate to Spark 3.5 Structured Streaming

- **Status:** Proposed — **not implemented**
- **Date:** 2026-09-27
- **Deciders:** Mehdi SAOUDI
- **Supersedes (on implementation):** [ADR-0006](0006-spark-streaming-dstream-api.md), [ADR-0007](0007-kafka-direct-stream.md), [ADR-0010](0010-driver-side-cassandra-writes.md)
- **Related:** [ADR-0019](0019-avro-and-schema-registry.md), [ADR-0024](0024-parent-pom-and-shared-module.md)

## Context

The processing layer is pinned to Spark 1.6.2 / Scala 2.10 / Kafka 0.8.2.1 by the constraint
chain in [ADR-0006](0006-spark-streaming-dstream-api.md). That pin now blocks four separate
things at once:

**1. Correctness — the restart gap.** The single worst defect in the system. Consumers call
`ssc.checkpoint(dir)` but construct contexts with `new JavaStreamingContext(...)`, so
checkpointed offsets are never read back, and with no `auto.offset.reset` the Kafka 0.8 direct
stream resumes at the **largest** offset. A restarted consumer skips everything produced while
it was down ([architecture §7.2](../architecture.md#72-where-the-guarantee-breaks-restart)).
The idempotent-upsert design ([ADR-0009](0009-at-least-once-with-idempotent-upserts.md)) is
built to absorb duplicates; it has no answer for gaps.

**2. Throughput — driver-side writes.** `rdd.collect()` caps write parallelism at one and
bounds batch size by driver heap ([ADR-0010](0010-driver-side-cassandra-writes.md)). Raising
the Kafka partition count — the first scaling step — changes nothing.

**3. Security.** Spark 1.6.2 (2016) is long end-of-life. No patches, on a JDK also pinned to 8.

**4. Everything downstream.** [ADR-0019](0019-avro-and-schema-registry.md) needs `from_avro`,
which exists only in the Spark 3.x SQL API. The Spark Cassandra connector needs a modern Spark.
`spark-submit` to a real cluster needs a modern Spark. Event-time windowing for trend
aggregation needs Structured Streaming.

Migration is a rewrite of both consumers, not a version bump — the DStream and Structured
Streaming APIs share almost nothing. That is why it is one decision rather than three.

## Decision

Rewrite `spark-processor` against **Spark 3.5.x / Scala 2.12** using **Structured Streaming**.

**Dependencies**

```xml
<spark.version>3.5.1</spark.version>
<scala.binary>2.12</scala.binary>
<!-- spark-sql_2.12, spark-sql-kafka-0-10_2.12 (both `provided`) -->
<!-- com.datastax.oss:java-driver-core:4.17.0 -->
```

Drop `spark-core_2.10`, `spark-streaming_2.10`, `spark-streaming-kafka_2.10`, `kafka_2.10`, and
`cassandra-driver-core:3.11.5` (driver 3.x is superseded by the 4.x `java-driver-core`). Raise
the module to **Java 11 or 17**.

**Read path** — explicit schema, offsets managed by the engine:

```java
StructType newsSchema = new StructType()
    .add("id", DataTypes.StringType).add("head", DataTypes.StringType)
    .add("body", DataTypes.StringType).add("link", DataTypes.StringType)
    .add("publishTime", DataTypes.StringType).add("id_actor", DataTypes.StringType);

Dataset<Row> news = spark.readStream().format("kafka")
    .option("kafka.bootstrap.servers", BROKER)
    .option("subscribe", TOPIC)
    .option("startingOffsets", "earliest")     // first run only; checkpoint wins after
    .option("maxOffsetsPerTrigger", 10000)     // bounds each batch — fixes the OOM path
    .load()
    .select(from_json(col("value").cast("string"), newsSchema).as("n"))
    .select("n.*");
```

**Write path** — `foreachBatch`, writing from executors:

```java
news.withColumn("common_words", callUDF("extractTags", col("body")))
    .writeStream()
    .option("checkpointLocation", CHECKPOINT_DIR)   // per-consumer, distinct
    .trigger(Trigger.ProcessingTime("20 seconds"))
    .foreachBatch((batch, batchId) -> batch.foreachPartition(rows -> {
        CqlSession session = SessionHolder.get();   // per-executor-JVM singleton
        PreparedStatement ps = SessionHolder.prepared(INSERT);
        rows.forEachRemaining(r -> session.execute(ps.bind(...)));
    }))
    .start().awaitTermination();
```

**Required alongside**, because they are the point of the exercise:

- Two **distinct** checkpoint keys — `spark.checkpoint.dir.actors` and
  `spark.checkpoint.dir.news` — fixing the shared-directory bug
  ([ADR-0017](0017-one-spark-application-per-topic.md)).
- `startingOffsets=earliest` on first run; thereafter the checkpoint is authoritative. **This
  is what closes the restart gap** — Structured Streaming's checkpoint is the offset store, and
  unlike `ssc.checkpoint` it is read on restart without opt-in.
- `maxOffsetsPerTrigger`, bounding batch size and removing the driver-OOM-on-backlog path.
- `processBody()` as a UDF or a `mapPartitions` function, so tag extraction runs on executors.
  Fix `stopwords` to a broadcast `HashSet` while moving it
  ([ADR-0015](0015-frequency-based-tag-extraction.md)).
- Retain `implements Runnable` + `main` and keep the two-application split
  ([ADR-0017](0017-one-spark-application-per-topic.md)); that decision is unaffected.

## Consequences

### Positive

- **The restart gap closes.** Offsets are committed to the checkpoint atomically with batch
  completion and read back automatically. This restores the at-least-once guarantee that
  [ADR-0009](0009-at-least-once-with-idempotent-upserts.md) assumes, which is the whole point.
- **Write parallelism becomes real.** `foreachPartition` on executors means raising the Kafka
  partition count finally increases throughput, unblocking
  [architecture §9.2](../architecture.md#92-scaling-path-in-dependency-order) steps 1–3.
- **Bounded batches.** `maxOffsetsPerTrigger` removes the unbounded-`collect()` OOM.
- **Deployable to a real cluster** via `spark-submit`, with `provided` scope so the JAR stops
  shading all of Spark.
- **Supported and patched**, on a supported JDK.
- **Unblocks [ADR-0019](0019-avro-and-schema-registry.md)** (`from_avro`) and makes TF-IDF or
  stateful trend aggregation tractable via `mapGroupsWithState` / event-time windows.
- **`from_json` with an explicit schema turns a rename into a null**, not a thrown exception —
  a malformed field yields a null column that can be filtered and routed
  ([ADR-0020](0020-dead-letter-topic.md)) rather than a dropped record.
- Datastax driver 4.x is current and actively maintained.

### Negative

- **Both consumers are rewritten.** `JavaPairInputDStream`, `foreachRDD`, `StringDecoder` and
  `JavaStreamingContext` all disappear. This is the largest single change proposed anywhere in
  these records, and it touches the only code that currently works end to end.
- **No incremental path.** DStreams and Structured Streaming cannot be mixed in one
  application, so this cannot land stream-by-stream within a consumer.
- **Cassandra session lifecycle becomes a real problem again** — exactly the problem
  [ADR-0010](0010-driver-side-cassandra-writes.md) avoided. A per-executor-JVM singleton must
  handle lazy init, thread safety and the fact that it is never explicitly closed.
- **Schemas must be declared.** `from_json` needs a `StructType`, which duplicates the wire
  contract a third time ([ADR-0005](0005-json-wire-format.md)) unless
  [ADR-0019](0019-avro-and-schema-registry.md) lands. Sequencing matters.
- **Driver 3.x → 4.x is a breaking API change**: `Cluster`/`Session` become `CqlSession`,
  `Cluster.builder()` becomes `CqlSession.builder()`. `CassandraConnector`,
  `KeyspaceCreator`, `TableCreator` and `CsvDataLoader` all change — so the migration is wider
  than the two consumers.
- **Java version split across modules** unless the producer is raised too, which argues for
  doing [ADR-0024](0024-parent-pom-and-shared-module.md) first.
- **Existing checkpoint directories are incompatible** and must be deleted, meaning a
  first-run offset decision on already-produced data.
- **No way to verify the result** — there are no tests, so a rewrite of the only working code
  path has nothing catching a regression. Tests should come first.

### Neutral

- `slf4j-simple` can revert to Logback; Spark 3.x uses log4j2 and the conflict differs.
- The 20-second cadence becomes `Trigger.ProcessingTime`, semantically equivalent.
- `spark-processor/pom.xml` gets materially shorter.

## Alternatives considered

### Fix the restart gap within Spark 1.6

Use `JavaStreamingContext.getOrCreate(CHECKPOINT_DIR, factory)`, set
`auto.offset.reset=smallest`, and give each consumer its own checkpoint directory. **Perhaps
20 lines, and it closes the single worst defect.** Rejected as the *end state* — it leaves an
EOL Spark and does nothing for the other three blockers — but it is strictly better as a
*first step*, and should be done regardless of whether this migration ever happens.

### Spark 2.4 / Scala 2.11 Structured Streaming

A smaller jump, and DStream code can coexist during transition. Rejected: Spark 2.4 is also
EOL, so it is the same rewrite for a shorter-lived result.

### Replace Spark with a plain `KafkaConsumer`

Removes a heavy dependency entirely and would handle current volume easily, with proper offset
commits and no session-serialisation problem. The most honest alternative — Spark earns nothing
today ([ADR-0010](0010-driver-side-cassandra-writes.md) has all computation on the driver).
Rejected because the enrichment roadmap (TF-IDF, windowed trends, reference joins) is the
reason Spark is here, and this is the migration that finally makes it available.

### Kafka Streams or Flink

Both better fits for per-record enrichment than Spark micro-batching, and Kafka Streams would
remove the cluster entirely. Rejected on scope: replacing the engine *and* the API at once,
with no tests, is a bigger bet than upgrading the engine already chosen.

## Verification (once implemented)

- `spark-processor/pom.xml` — `spark-sql-kafka-0-10_2.12:3.5.x` `provided`,
  `java-driver-core:4.17.0`, no `_2.10` artifact, `maven.compiler.release` ≥ 11.
- Both consumers use `spark.readStream()` / `writeStream()`; no `JavaStreamingContext`.
- `config.properties` has two distinct checkpoint keys.
- **Acceptance test for the actual goal:** produce 10 records with the consumer stopped, start
  the consumer, assert all 10 land in Cassandra. This must fail before the change and pass
  after.

## Notes

Sequencing: [ADR-0024](0024-parent-pom-and-shared-module.md) → **write tests** → the Spark 1.6
`getOrCreate` stopgap → this migration → [ADR-0019](0019-avro-and-schema-registry.md). The
stopgap is not wasted work; it gives a correct system to compare the rewrite against.