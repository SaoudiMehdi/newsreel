# ADR-0020: Add a dead-letter topic

- **Status:** Proposed — **not implemented**
- **Date:** 2026-09-27
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0009](0009-at-least-once-with-idempotent-upserts.md), [ADR-0005](0005-json-wire-format.md), [ADR-0023](0023-observability-stack.md)

## Context

Both consumers handle per-record failure identically:

```java
rdd.collect().forEach(record -> {
    try {
        /* parse JSON, bind, execute */
    } catch (Exception e) {
        log.error("Failed to process news record: {}", e.getMessage());
    }
});
```

That `catch` is deliberate and load-bearing — without it one malformed record fails the batch,
the batch retries, fails again, and the stream wedges. Keeping the pipeline alive is the right
call.

The cost is that **the record is gone**. There is no retry, no quarantine, no record of what
was lost. Under [ADR-0002](0002-kappa-architecture.md) the data cannot be re-fetched, and once
it ages out of Kafka retention it is unrecoverable.

Worse, the `catch (Exception e)` is indiscriminate. Two categories with opposite correct
responses are treated the same:

| Category | Cause | Correct response |
|---|---|---|
| **Poison record** | Malformed JSON, missing field, unparseable `publishTime` | Quarantine — retry will never succeed |
| **Transient failure** | Cassandra down, write timeout, node overloaded | Retry — the record is fine |

Today a Cassandra outage during one 20-second batch silently discards every record in it. The
data was valid, the pipeline was healthy, and the loss is invisible beyond `log.error` lines
that nothing watches. `e.getMessage()` is logged without the stack trace or the payload, so
even post-hoc diagnosis is guesswork.

And this interacts badly with [ADR-0009](0009-at-least-once-with-idempotent-upserts.md):
at-least-once presumes failure leads to retry. Here failure leads to a log line, so the
guarantee does not hold for any record that throws.

## Decision

Route unprocessable records to a **dead-letter topic**, and distinguish poison records from
transient failures.

**Topic:** `DeadLetterTopic`, single topic for both streams, longer retention than the source
topics (e.g. 30 days).

**Envelope** — enough context to diagnose and replay without the original topic:

```json
{
  "originalTopic": "NewsTopic",
  "originalPartition": 0,
  "originalOffset": 12345,
  "originalKey": "rn1234567",
  "originalValue": "<raw payload, verbatim>",
  "failureType": "DESERIALIZATION | VALIDATION | SINK_WRITE",
  "exceptionClass": "org.json.JSONException",
  "exceptionMessage": "JSONObject[\"body\"] not found.",
  "stackTrace": "...",
  "consumerApp": "imdb-news-consumer",
  "failedAt": "2026-09-27T14:32:11Z",
  "attemptCount": 3
}
```

**Classification:**

- `JSONException`, `IllegalArgumentException`, `ArrayIndexOutOfBoundsException` →
  **poison**: DLQ immediately, no retry.
- `NoHostAvailableException`, `WriteTimeoutException`, `OperationTimedOutException` →
  **transient**: retry with exponential backoff (3 attempts), then DLQ.
- Anything else → poison, and treat the classification gap as a bug to fix.

A `KafkaProducer` in each consumer publishes the envelope. If the DLQ write itself fails, log
at `ERROR` with the full payload — the last resort must at least be recoverable from logs.

**Alerting** ([ADR-0023](0023-observability-stack.md)): any non-zero DLQ production rate alerts.
A DLQ nobody watches is a slower way to lose data.

**Replay:** a standalone `DeadLetterReplayer` reading `DeadLetterTopic` and re-publishing
`originalValue` to `originalTopic`. Safe because writes are idempotent upserts
([ADR-0009](0009-at-least-once-with-idempotent-upserts.md)) — replaying a record that partly
succeeded cannot corrupt anything.

## Consequences

### Positive

- **Failures stop being silent.** A DLQ with a rate metric turns invisible loss into a
  monitorable signal — the most valuable part of this change.
- **A Cassandra outage stops destroying data.** Transient failures retry, and survivors are
  quarantined for replay rather than dropped.
- **The at-least-once guarantee becomes true for failing records too**, closing the gap in
  [ADR-0009](0009-at-least-once-with-idempotent-upserts.md).
- **Poison records become debuggable.** The raw payload plus stack trace plus source offset is
  everything needed to reproduce; today there is a truncated message with no payload.
- **Schema-change accidents become survivable.** A producer-side rename
  ([ADR-0005](0005-json-wire-format.md)) currently destroys a stream silently; with a DLQ every
  record is preserved and replayable once the mismatch is fixed.
- **The batch still never wedges**, so the property the current `catch` provides is preserved.
- Retention decoupled from the source topics gives a wider recovery window than replay alone.

### Negative

- **A DLQ nobody reads is theatre.** Without the alerting in
  [ADR-0023](0023-observability-stack.md) this converts silent loss into silent loss with extra
  steps, plus a topic that grows unnoticed. **The alert is not optional.**
- **A `KafkaProducer` inside the consumers**, so the processing layer now produces as well as
  consumes: another connection, another failure mode, another lifecycle to close.
- **Classification is guesswork that will be wrong.** The exception-to-category mapping is a
  hand-maintained list; a driver version change or a new exception type silently falls into the
  poison bucket and a retryable record is quarantined.
- **Retry inside a batch extends batch duration.** Three attempts with backoff against a
  Cassandra outage can push a 20-second batch well past its interval, causing scheduling delay
  and a growing backlog — which then interacts with the unbounded `collect()`
  ([ADR-0010](0010-driver-side-cassandra-writes.md)).
- **Ordering is lost for DLQ'd records.** A replayed record arrives long after its successors.
  Harmless under idempotent upserts, but it breaks the per-key ordering
  [ADR-0004](0004-topic-per-entity-keyed-by-id.md) provides.
- **The DLQ can itself fail**, and there is no dead-letter for the dead-letter.
- **Replay needs care** — replaying the whole topic re-processes records that later succeeded,
  so the replayer needs a marker or a time window.

### Neutral

- One shared topic for both streams keeps operations simple; `originalTopic` preserves the
  distinction.
- With [ADR-0019](0019-avro-and-schema-registry.md), `DESERIALIZATION` failures largely
  disappear — a registry-validated schema makes them a build-time error. The DLQ then mostly
  carries `SINK_WRITE`, which is the category that matters most anyway.
- `originalValue` as raw bytes means the envelope survives a payload-format change.

## Alternatives considered

### Log the full payload, no DLQ

Add the payload and stack trace to the existing `log.error`. Nearly free, requires no new
infrastructure, and makes loss diagnosable — recovery becomes grep-and-hand-replay. **The
right first step**, and it should ship regardless. Rejected as the end state: log retention is
shorter and less reliable than a Kafka topic, and there is no programmatic replay.

### Fail the batch and let Spark retry

Correct for transient failures and catastrophic for poison records: the batch retries forever
and the stream stops permanently. A poison record becomes an outage.

### Write failures to a Cassandra table

`failed_records` keyed by source offset. Workable, and avoids a second Kafka producer. Rejected
because the most common serious failure *is* Cassandra being unavailable — the error sink must
not share a failure domain with the primary sink.

### Skip and count, with a metric only

A counter incremented on drop, alerting on non-zero. Cheap, and surfaces the problem without a
DLQ. Rejected as strictly less useful for the same effort — the record is still gone — though
it is a reasonable interim alongside full-payload logging.

## Verification (once implemented)

- `DeadLetterTopic` created; a `KafkaProducer` in each consumer.
- Failure classification is a named, testable method, not an inline `catch`.
- `DeadLetterReplayer` entry point exists.
- Prometheus alert on DLQ production rate > 0.
- **Acceptance test:** produce a record with a missing required field; assert it appears on
  `DeadLetterTopic` with the raw payload, and that the batch still commits.