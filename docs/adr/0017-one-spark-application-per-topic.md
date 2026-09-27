# ADR-0017: One Spark application per topic

- **Status:** Accepted
- **Date:** 2026-09-27 (retrospective — decision made during initial development)
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0004](0004-topic-per-entity-keyed-by-id.md), [ADR-0007](0007-kafka-direct-stream.md), [ADR-0010](0010-driver-side-cassandra-writes.md)

## Context

With two topics ([ADR-0004](0004-topic-per-entity-keyed-by-id.md)) there are two DStreams to
consume, and Spark allows either shape: one `JavaStreamingContext` with two streams sharing a
batch interval and an executor pool, or two independent applications.

The two workloads are not alike:

| | Actor stream | News stream |
|---|---|---|
| Volume | ≤ 6 records/day | tens/day |
| Payload | ~200 bytes | kilobytes |
| Per-record work | parse 5 fields, upsert | tokenise, filter 429 stopwords, rank, upsert |
| CPU profile | negligible | the only CPU-bound step in the system |
| Extra resource | — | `stopwords.txt` loaded into memory |
| Change frequency | stable | actively iterated ([ADR-0015](0015-frequency-based-tag-extraction.md)) |

Within one `StreamingContext`, both streams share a single batch interval, a single scheduler
and a single executor pool. Under Spark's default FIFO job scheduling, the news batch's
tokenisation work would queue ahead of the trivial actor batch. The mismatch is a factor of
thousands in per-record cost.

Operationally, the asymmetry matters more than the throughput. News enrichment is the code
under active development; actor handling is finished. Sharing a context means every experiment
in the tag extractor restarts actor consumption too.

## Decision

Run **two independent applications**, each with its own `main`, `SparkConf`,
`JavaStreamingContext`, Cassandra session and prepared statement:

```java
public class ActorStreamConsumer implements Runnable {
    public static void main(String[] args) { new ActorStreamConsumer().run(); }
}
public class NewsStreamConsumer implements Runnable {
    public static void main(String[] args) { new NewsStreamConsumer().run(); }
}
```

Distinct Spark application names (`imdb-actor-consumer`, `imdb-news-consumer`), both
`local[*]`, both on a 20-second batch interval from the shared
`spark.batch.duration.ms`. Each runs as its own JVM, started separately per the README.

## Consequences

### Positive

- **Independent failure domains.** An OOM or an unhandled error in news enrichment leaves
  actor ingestion running, and vice versa.
- **Independent deployment.** Iterating on `processBody()` restarts only the news consumer —
  the property that matters most in practice, given that is the code being changed.
- **No scheduler contention.** Neither workload queues behind the other; the CPU-bound news
  batch cannot delay actor writes.
- **Independent tuning.** Batch interval, parallelism and memory can be set per workload. The
  news consumer can be given a longer interval and more memory without touching the actor
  consumer.
- **Resources are loaded only where needed** — `stopwords.txt` lives in the news consumer's
  heap alone.
- Each application is a small, single-purpose class that can be read end to end.

### Negative

- **The checkpoint-directory collision.** Both read `spark.checkpoint.dir`, and
  `config.properties` defines it once as `/tmp/spark-checkpoint`. Their distinct in-code
  defaults (`…-actors`, `…-news`) are shadowed. Two `StreamingContext`s writing one checkpoint
  directory is unsupported, and this bug exists *because* there are two applications sharing
  one config file. Each needs its own key. See
  [architecture §12](../architecture.md#12-known-limitations).
- **Duplicated bootstrap.** Config loading, `SparkConf` construction, checkpoint setup,
  Cassandra connection, prepared-statement creation, `createDirectStream`, `foreachRDD`,
  `awaitTermination` — about 30 lines repeated almost verbatim. A shared abstract base class
  would collapse it; the divergence risk is real and already visible in the checkpoint
  defaults.
- **Two JVMs, two overheads.** Under `local[*]` each claims all available cores, so on one
  machine they oversubscribe the CPU and fight each other. Neither is configured to reserve a
  share.
- **Two Cassandra sessions, two connection pools** to the same cluster.
- **Two processes to start, supervise and stop**, manually
  ([ADR-0021](0021-docker-compose-local-environment.md)).
- **Shared batch interval by configuration**, so the per-workload tuning this decision enables
  is not actually exercised — one key drives both.

### Neutral

- Both implement `Runnable` and expose `main`, so they can be started in-process or as
  separate JVMs. Nothing currently uses the in-process option.
- On a real cluster this becomes two `spark-submit` jobs with independent resource allocation,
  which is where the decision pays off properly.
- With driver-side writes ([ADR-0010](0010-driver-side-cassandra-writes.md)), separate
  processes at least give two write threads rather than one — an accidental benefit.

## Alternatives considered

### One `StreamingContext` with two DStreams

Fewer processes, one Cassandra session, one checkpoint directory (removing that bug), and no
duplicated bootstrap. Rejected on coupled lifecycle and shared scheduling: a failure in either
stream fails the context, an iteration on the tag extractor restarts both, and FIFO scheduling
lets the expensive batch delay the cheap one.

### One application, both topics in one direct stream

`createDirectStream` accepts a set of topics, so a single stream could carry both and branch on
topic name. Rejected: it reintroduces the type discrimination that
[ADR-0004](0004-topic-per-entity-keyed-by-id.md) exists to avoid, forces one batch interval
and one parallelism, and makes the per-record cost distribution wildly uneven within a
partition.

### One shared base class, two `main`s

Keeps independent processes while removing the duplicated bootstrap — the same decision with
the duplication cost removed. Not rejected on merit, just not done. **This is the cleanest
refinement available** and it does not change the architecture.

## Verification

- `ActorStreamConsumer.main()` and `NewsStreamConsumer.main()` — separate entry points, each
  constructing its own `SparkConf` and `JavaStreamingContext`.
- `setAppName("imdb-actor-consumer")` / `setAppName("imdb-news-consumer")`.
- Both read `spark.checkpoint.dir` and `spark.batch.duration.ms` from the same
  `config.properties`.
- README "Run" section — separate terminals per consumer.