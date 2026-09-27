# ADR-0010: Write to Cassandra from the driver via `collect()`

- **Status:** Accepted
- **Date:** 2026-09-27 (retrospective — decision made during initial development)
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0006](0006-spark-streaming-dstream-api.md), [ADR-0007](0007-kafka-direct-stream.md), [ADR-0018](0018-migrate-to-structured-streaming.md) (proposed replacement)

## Context

Both consumers must write each record in a micro-batch to Cassandra. Spark offers the
obvious distributed pattern:

```java
rdd.foreachPartition(iter -> {
    // runs on an executor
    Session session = /* must be obtained here */;
    while (iter.hasNext()) { session.execute(...); }
});
```

That pattern has one hard requirement: the closure must be serialisable, and the Cassandra
`Session` and `PreparedStatement` are not. Getting a session onto an executor means one of:

- a `static`/singleton holder with lazy per-JVM initialisation, plus the lifecycle question
  of when it is ever closed;
- a broadcast wrapper implementing `Serializable` with a `transient` session and custom
  deserialisation;
- the DataStax **Spark Cassandra connector**, which solves this properly — but the version
  compatible with Spark 1.6 / Scala 2.10 is `spark-cassandra-connector_2.10:1.6.x`, which
  pulls in **driver-core 3.0.x** while this module uses **3.11.5**, and requires the RDD to
  be a typed `JavaRDD<Row>` or a case-class/bean mapping rather than raw JSON strings.

Meanwhile the actual workload is: **at most a few dozen records per 20-second batch**,
sourced from single-partition topics ([ADR-0004](0004-topic-per-entity-keyed-by-id.md)),
running on `local[*]` — a single JVM where "driver" and "executor" are the same process and
distributing the write buys no parallelism whatsoever.

So the choice was between meaningful serialisation plumbing (or a dependency conflict) and
a pattern that is trivially correct at this scale and demonstrably wrong at any other.

## Decision

Collect each batch to the driver and write sequentially from there.

```java
CassandraConnector connector = new CassandraConnector();   // driver
connector.connectdb(CASSANDRA_HOST, CASSANDRA_PORT);
PreparedStatement ps = connector.getSession().prepare(insertQuery);

stream.foreachRDD(rdd -> {
    if (rdd.count() == 0) return;
    rdd.collect().forEach(record -> {
        try {
            /* parse JSON, ps.bind(...), session.execute(...) */
        } catch (Exception e) {
            log.error("Failed to process record: {}", e.getMessage());
        }
    });
});
```

The session and prepared statement are created once per application on the driver, and
never cross a serialisation boundary. `foreachRDD`'s function body executes on the driver,
so the closure is never shipped anywhere.

**This is explicitly a scale-bounded decision.** It is correct only while a batch fits in
driver heap and parallelism is not needed.

## Consequences

### Positive

- **No serialisation problem at all.** The session, the prepared statement and the logger
  all stay in one JVM. This removes an entire class of `NotSerializableException` debugging
  that Spark newcomers lose days to.
- **`PreparedStatement` is prepared exactly once** per application, not once per partition
  per batch.
- **No dependency conflict.** Keeps `cassandra-driver-core:3.11.5` — patched and current —
  instead of being dragged back to 3.0.x by the connector.
- **Per-record error isolation is straightforward.** One `try/catch` inside a plain Java
  loop; a poison record is logged and skipped, and the batch completes.
- Trivially debuggable: stack traces are local, breakpoints work, no executor logs to chase.

### Negative

- **Write parallelism is permanently 1.** Raising the Kafka partition count — the first and
  cheapest scaling step ([architecture §9.2](../architecture.md#92-scaling-path-in-dependency-order))
  — changes nothing, because every record still funnels through one driver thread executing
  synchronous `session.execute()` calls. **This decision is the binding constraint on
  throughput**, and it blocks the scaling path at step 2.
- **`rdd.collect()` is unbounded.** The entire batch is materialised in driver heap. With
  `spark.streaming.kafka.maxRatePerPartition` unset ([ADR-0007](0007-kafka-direct-stream.md)),
  a backlog after downtime is consumed in a single batch — so the failure mode is: consumer
  is down for an hour, restarts, tries to collect an hour of kilobyte-sized article bodies,
  and OOMs the driver. (Today masked by the restart gap skipping the backlog entirely — one
  bug hiding another.)
- **`session.execute()` is synchronous**, so latency is `records × round-trip`. Even
  single-threaded, `executeAsync()` with bounded in-flight requests would be several times
  faster.
- **Spark is doing nothing useful.** The engine reads from Kafka and then all computation
  happens in a plain Java loop on the driver. `processBody()` — the one CPU-bound step —
  runs on the driver too. At this point Spark is an expensive Kafka consumer.
- **Cassandra's token-aware routing is wasted.** Writes from one node cannot be
  coordinator-local across a cluster.

### Neutral

- Under `local[*]` there is no distinction between driver and executor, so the performance
  cost today is the serial `execute()` calls, not the `collect()` hop.
- `rdd.count()` before `collect()` is a second pass over the RDD. Negligible here, and it
  does avoid logging empty batches.
- The `CassandraConnector` is closed in the `finally` after `awaitTermination()`, so the
  session lives for the application's lifetime — correct for this pattern.

## Alternatives considered

### `foreachPartition` with a static session holder

The standard fix, and the right one. A `static volatile Session` with double-checked lazy
init per executor JVM, statements prepared per partition. Rejected at the time because the
JVM-lifecycle and close semantics needed care for zero benefit under `local[*]`. **This is
the migration target**, and it is worth doing even before
[ADR-0018](0018-migrate-to-structured-streaming.md).

### DataStax Spark Cassandra connector

`saveToCassandra` handles sessions, token-aware routing, batching and retries properly.
Rejected on the hard dependency conflict: the Spark 1.6 / Scala 2.10 line requires
driver-core 3.0.x against this module's 3.11.5, and it wants typed RDDs rather than raw
JSON strings. Unblocked by the Spark upgrade.

### Broadcast a serialisable session wrapper

`Serializable` holder with a `transient` session reconnecting on deserialisation. Rejected
as strictly more complex than the static holder with no advantage.

### Write from the producer, skip Spark

Would remove the problem by removing the component. Rejected — it re-couples fetch to
persist, which is exactly what [ADR-0003](0003-kafka-as-ingestion-buffer.md) exists to
prevent.

## Verification

- `ActorStreamConsumer.run()` / `NewsStreamConsumer.run()` — session and
  `PreparedStatement` created before `createDirectStream`; `stream.foreachRDD(rdd ->
  rdd.collect().forEach(...))`.
- No `foreachPartition`, no `mapPartitions` anywhere in `spark-processor`.
- `spark-processor/pom.xml` has no `spark-cassandra-connector` dependency.

## Notes

Threshold for revisiting: a batch large enough that `collect()` pressures driver heap, or a
topic partition count above 1. Either condition makes this decision actively harmful rather
than merely unambitious.