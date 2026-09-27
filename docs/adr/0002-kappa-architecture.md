# ADR-0002: Adopt a Kappa (stream-only) architecture

- **Status:** Accepted
- **Date:** 2026-09-27 (retrospective — decision made during initial development)
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0003](0003-kafka-as-ingestion-buffer.md), [ADR-0009](0009-at-least-once-with-idempotent-upserts.md), [ADR-0012](0012-csv-local-cache-tier.md)

## Context

The domain — actor profiles, filmographies, and a continuous feed of news articles — is
the textbook setup for a Lambda architecture: a batch layer recomputing accurate views
over all history, a speed layer providing low-latency approximations, and a serving layer
merging the two.

Lambda's batch layer, though, rests on one assumption: **there is an immutable master
dataset that can be re-read in full, cheaply.** That assumption does not hold here.

- The master dataset is the IMDb Alternative API, which is **request-metered per key**.
  A full re-read is not slow, it is *expensive*, and at a large enough scope it is simply
  not purchasable.
- The API is **pull-only with no change feed and no bulk export**. There is no endpoint
  that says "everything that changed since T".
- The API returns **only currently-published news** for an actor. Yesterday's articles are
  not retrievable. A batch job scheduled for tonight cannot recompute this morning's
  stream — the source has already moved on.

So the batch layer would have nothing authoritative to recompute *from*. It would either
re-read a partial, drifting snapshot of the API, or read back from the same Kafka topics
the speed layer consumed — at which point it is not a batch layer, it is a replay of the
stream, which is exactly Kappa.

The remaining Lambda argument is fault recovery: reprocess history after fixing an
enrichment bug. That is real, and Kappa answers it with a Kafka replay — bounded by
retention rather than unbounded, but sufficient for the actual recovery window we care
about (hours to days, not years).

## Decision

Implement a **Kappa architecture**: one processing path, streaming only.

| Layer | Implementation |
|---|---|
| Speed layer | Kafka topics + Spark Streaming consumers |
| Serving layer | Cassandra `imdb_keyspace2` |
| Batch layer | **none** |

Reprocessing means resetting consumer offsets and replaying the Kafka log. The replay
horizon is Kafka's retention, deliberately accepted as the practical recovery window.

`api.DataSeedRunner` is **not** a batch layer. It is a manual, one-off bootstrap that
writes CSV snapshots of slow-moving reference data; it does not recompute serving views
and does not run on a schedule ([ADR-0012](0012-csv-local-cache-tier.md)).

## Consequences

### Positive

- **One code path, one set of semantics.** No risk of the batch and speed layers computing
  subtly different views of the same field — Lambda's most expensive failure mode.
- Roughly half the components to build, deploy and reason about.
- Correctness rests on idempotent upserts ([ADR-0009](0009-at-least-once-with-idempotent-upserts.md))
  rather than on merge logic in the serving layer. Replays converge instead of needing
  reconciliation.
- Fits the API's economics: nothing in the design encourages re-fetching.

### Negative

- **Reprocessing history is bounded by Kafka retention.** Once a record ages out, the
  ability to recompute its derived fields (e.g. re-running tag extraction with a better
  algorithm) is gone permanently. If that matters, an archival sink is needed — and that
  is a batch layer by another name.
- **No independent recomputation to validate against.** A silent bug in enrichment
  produces wrong data with nothing to cross-check it.
- The serving store is the only place derived values exist. Losing Cassandra without a
  replayable Kafka window means the data is gone.

### Neutral

- Historical correctness is traded for operational simplicity. That is the right trade at
  this scale and the wrong one at a scale where audit matters.
- Adding a batch layer later is additive and does not invalidate this record — it would
  supersede it.

## Alternatives considered

### Full Lambda architecture

Rejected for the reason above: no re-readable master dataset. Adding S3/HDFS raw-event
archival *and* a scheduled Spark batch job would buy unbounded reprocessing, at the cost
of a second pipeline whose only input would be an archive of the Kafka log — the
complexity of Lambda with the source fidelity of Kappa.

### Batch-only (scheduled polling, no stream)

A cron job polling the API and upserting Cassandra directly would serve today's volume
with far less machinery. Rejected because it couples fetch to process: any failure in
enrichment — a bad parse, Cassandra down, a bug in the tag extractor — costs a re-fetch
against a metered API. The durable log is what makes the fetch a one-time cost.

### Archive raw events to object storage alongside the stream

Deferred, not rejected. This is the cheapest path to unbounded replay and does not require
a batch *processing* layer, only a sink. Worth a future ADR if the retention limit bites.

## Verification

- No batch scheduler, no object-storage dependency, no HDFS in either `pom.xml`.
- `spark-processor` contains only `JavaStreamingContext`-based entry points.
- `DataSeedRunner.main()` requires manual uncommenting of each step — it is not automated.

## Notes

- Jay Kreps, [Questioning the Lambda Architecture](https://www.oreilly.com/radar/questioning-the-lambda-architecture/)