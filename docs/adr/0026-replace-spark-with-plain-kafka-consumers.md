# ADR-0026: Replace Spark with plain Kafka consumers

- **Status:** Accepted — implemented 2026-09-28
- **Date:** 2026-09-27
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** [ADR-0006](0006-spark-streaming-dstream-api.md), [ADR-0007](0007-kafka-direct-stream.md), [ADR-0010](0010-driver-side-cassandra-writes.md), [ADR-0018](0018-migrate-to-structured-streaming.md) (rejects the upgrade path in favour of removal)
- **Related:** [ADR-0009](0009-at-least-once-with-idempotent-upserts.md), [ADR-0016](0016-standalone-maven-modules.md), [ADR-0017](0017-one-spark-application-per-topic.md), [ADR-0024](0024-parent-pom-and-shared-module.md), [ADR-0028](0028-general-news-api-with-inline-relevance-agent.md)

## Context

Three separate lines of reasoning converge on the same conclusion, arrived at over the
course of deciding this project stays personal and non-commercial rather than scaling to
a real business.

**Spark is doing no distributed work today, and it's not going to start.** ADR-0010
already conceded this: every batch is `rdd.collect()`'d to the driver and processed in a
plain loop, so "at this point Spark is an expensive Kafka consumer." The one thing that
was keeping it around — the enrichment roadmap (TF-IDF, windowed trends,
[ADR-0015](0015-frequency-based-tag-extraction.md)) — is now itself scoped down to a
single synchronous LLM call per article ([ADR-0028](0028-general-news-api-with-inline-relevance-agent.md)),
which needs no distributed engine at all. There is no remaining workload, current or
planned, that benefits from Spark.

**The restart-data-loss gap is specific to the old Kafka 0.8 direct-stream approach, not
to streaming in general.** `ssc.checkpoint(dir)` is called but never read back
([ADR-0007](0007-kafka-direct-stream.md)), and with no `auto.offset.reset` set, a
restarted consumer resumes at the tail and skips everything produced while it was down.
A modern Kafka consumer group commits offsets as a matter of course — this bug is an
artifact of the specific 1.6-era mechanism, not an unavoidable cost of processing a
stream.

**Dropping Spark removes the reason [ADR-0016](0016-standalone-maven-modules.md) gave
for rejecting a parent POM.** That decision's whole justification was that the two
modules need genuinely incompatible dependency versions — Spark's Scala 2.10 / Kafka 0.8
pin against the producer's modern client. Remove Spark, and that conflict disappears;
[ADR-0024](0024-parent-pom-and-shared-module.md) stops being blocked and becomes the
obvious default rather than a stretch goal.

## Decision

Remove Spark entirely from the processing module. Replace `ActorStreamConsumer` and
`NewsStreamConsumer` with two plain `KafkaConsumer<String,String>` loops —
`ActorConsumer` and `NewsConsumer` — using a current Kafka client (aligned with the
producer's `kafka-clients` version), each still its own process, preserving the
one-process-per-topic *pattern* from [ADR-0017](0017-one-spark-application-per-topic.md)
even though the underlying technology changes.

Each loop:

```java
consumer.subscribe(Collections.singletonList(TOPIC));
while (running) {
    ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
    for (ConsumerRecord<String, String> record : records) {
        try {
            process(record);              // parse, (agent call for news), Cassandra upsert
            consumer.commitSync(offsetFor(record));   // commit only after the write succeeds
        } catch (Exception e) {
            log.error("Failed to process {}: {}", record.key(), e.getMessage());
            // no commit — record is redelivered on restart
        }
    }
}
```

Configuration: `group.id` per consumer, `enable.auto.commit=false`,
`auto.offset.reset=earliest`. No checkpoint directory, no `local[*]`, no batch-duration
setting — replaced entirely by standard consumer-group semantics.

`NewsConsumer` additionally makes the inline agent call per record
([ADR-0028](0028-general-news-api-with-inline-relevance-agent.md)) before deciding
whether to write.

## Consequences

### Positive

- **The restart gap closes as a direct consequence of the commit strategy, not as a
  separate fix.** Committing the offset only after a successful write means a crash
  between poll and commit simply causes that record to be redelivered on restart — safe
  because writes are idempotent upserts ([ADR-0009](0009-at-least-once-with-idempotent-upserts.md)).
  The guarantee that ADR-0009 always assumed now actually holds across restarts, not just
  across in-run retries.
- **Removes an end-of-life dependency and the JDK-8 constraint it forced.** No more
  Spark 1.6.2 / Scala 2.10 / Kafka 0.8 client.
- **No driver-collect bottleneck to fix, because there's no batching layer to fix it in.**
  Each record (or small manually-flushed group) is processed and committed on its own; if
  parallelism is ever needed, running more instances in the same consumer group with more
  partitions is a config change, not a rewrite.
- **Unblocks [ADR-0024](0024-parent-pom-and-shared-module.md).** The dependency conflict
  that justified [ADR-0016](0016-standalone-maven-modules.md) disappears.
- Simpler mental model, less code, no Spark test harness or `local[*]` quirks to reason
  about.

### Negative

- **Loses whatever future optionality Spark held for genuinely distributed or stateful
  work** (windowed aggregation, corpus-wide joins). If that ever becomes real, it's a
  reintroduction, not a resumption — none of the removed code would still exist to build
  on.
- **A plain consumer still needs its own poison-record handling.** This doesn't reduce
  the need for [ADR-0020](0020-dead-letter-topic.md) — it just moves the same `try/catch`
  into a different loop shape.
- **`commitSync()` per record has a per-record broker round trip.** Negligible at this
  project's confirmed volume; would need batched commits (every N records or every T
  seconds) if volume grew meaningfully — a known, cheap next step, not a redesign.

### Neutral

- The one-process-per-topic pattern survives; only the technology under it changes.
- `spark-processor` became a misnomer as a module name once Spark was removed — renamed to
  `stream-processor` alongside this change rather than left stale.

## Alternatives considered

### Keep Spark, migrate to Structured Streaming ([ADR-0018](0018-migrate-to-structured-streaming.md))

The previously-proposed path. Rejected here specifically: it was justified by a future
distributed/stateful workload that no longer exists now that enrichment is a single
synchronous call ([ADR-0028](0028-general-news-api-with-inline-relevance-agent.md)).
Migrating a large dependency for a workload that was designed away is the wrong call.

### Keep Spark 1.6, apply the in-place restart-gap stopgap (`getOrCreate`, per-consumer checkpoint dirs)

Smaller change, closes the correctness bug without a rewrite. Rejected for the same
reason as above — there's no longer a workload driving the decision to keep Spark at all,
so patching it forward serves no purpose the removal doesn't already serve better.

### Kafka Streams

A proper stream-processing library — exactly-once semantics and stateful operators
without an external cluster, genuinely a reasonable middle ground between "raw consumer
loop" and "Spark." Passed over here in favour of the simplest possible mechanism given
the confirmed personal scale, but worth reconsidering if the workload ever outgrows what
a plain loop comfortably handles.

## Verification

- No Spark dependency remains in the processing module's `pom.xml`. **Confirmed.**
- The module directory and `artifactId` were renamed from `spark-processor` to
  `stream-processor` (`git mv`, preserving history). **Confirmed.**
- Both consumers use `KafkaConsumer` with `enable.auto.commit=false` and `commitSync()`
  called only after a successful Cassandra write. **Confirmed** (`ActorConsumer.java`,
  `NewsConsumer.java`).
- Clean compile on both modules, on both Java 17 and Java 21. **Confirmed.**
- Smoke-tested `ActorConsumer` standalone: joins the consumer group, subscribes to the
  topic, attempts the Cassandra connection, and shuts down cleanly on `wakeup()` — no
  JPMS/reflection issue with the old Cassandra 3.x driver on either JDK. **Confirmed.**
- **Acceptance test — not yet run, no live broker/Cassandra available in this
  environment:** kill a consumer mid-processing against real infrastructure, restart it,
  and confirm no record produced during the outage is skipped, and any reprocessed
  record produces an identical row. This is the test that actually proves the
  restart-gap fix end to end; the checks above establish that the mechanism is wired
  correctly, not that it behaves correctly under a real broker restart. Worth running
  before treating this as fully proven.

## Notes

This ADR, [ADR-0027](0027-tmdb-as-sole-data-provider.md) and
[ADR-0028](0028-general-news-api-with-inline-relevance-agent.md) form one coherent
rewrite, but this one stands on its own merits — it fixes a real correctness bug and
removes real dependency risk independent of whether the provider swap ever happens.