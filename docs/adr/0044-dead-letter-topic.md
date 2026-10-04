# ADR-0044: Keep unprocessable records in a dead-letter topic, and replay them

- **Status:** Accepted
- **Date:** 2026-10-05
- **Deciders:** Mehdi SAOUDI
- **Implements, with changes:** [ADR-0020](0020-dead-letter-topic.md). ADR-0020 stays as written (Proposed) and is not edited.
- **Related:** [ADR-0009](0009-at-least-once-with-idempotent-upserts.md), [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md), [ADR-0040](0040-end-to-end-checks-in-github-actions.md), [ADR-0023](0023-observability-stack.md)

## Context

`CommitAfterWriteLoop`, shared by `ActorConsumer` and `NewsMatcher`, splits failures two ways:

- **Transient** failures, such as Cassandra being unreachable: the partition is rewound and
  paused, with backoff, until the write succeeds. Nothing is committed past.
- **Anything else**, such as malformed JSON or a missing field: retrying can never succeed,
  so the record was **logged and committed past**.

That second path was the pipeline's one deliberate break in "no loss once in Kafka"
(architecture §7.2, limitation 5). A skipped record survived only as a log line. It couldn't
be counted, inspected with its payload, or replayed after a fix, and once the source topic's
retention expired, it was gone.

ADR-0020 proposed a dead-letter topic for this, for the earlier Spark-based system. Two of
its details don't fit the current loop:

- It sends records to the dead-letter topic **after 3 failed transient retries**. With
  `CommitAfterWriteLoop`, a Cassandra outage of a few minutes would then empty perfectly good
  records into the dead-letter topic. Today's indefinite retry with backoff is the right
  behaviour for transient failures.
- If the dead-letter write itself fails, it **logs and moves on**, which is the same loss it
  set out to remove.

## Decision

**A record the loop can never process is published to `DeadLetterTopic`, with an envelope
saying where it came from and why, before its offset is committed. A `DeadLetterReplayer`
sends dead letters back to their original topic once the cause is fixed.**

- **Only records that can never succeed are dead-lettered.** Transient failures keep
  retrying indefinitely, as before. So the dead-letter topic holds real problems, never the
  side effects of an outage.
- **The envelope** follows ADR-0020:
  - `originalTopic`, `originalPartition`, `originalOffset`;
  - `originalKey`, and `originalValue` **verbatim**;
  - `failureType` (`UNPROCESSABLE`), `exceptionClass`, `exceptionMessage`, and the first 15
    lines of the stack trace;
  - `consumerApp`, `failedAt`, `attemptCount`.

  It's keyed by the original key.
- **Never dropped.** The envelope is sent synchronously and acknowledged by all replicas
  before the loop commits past the original. If that send fails, the record is treated as
  transient: the partition is rewound, paused and retried. A record therefore always ends up
  either processed or in the dead-letter topic.
- **One topic for both consumers:** `DeadLetterTopic`, created by `kafka-init` with one
  partition (dead letters are rare) and **30-day retention**, longer than the source topics,
  so there's time to notice, fix and replay.
- **Replay:** `DeadLetterReplayer [--topic NewsTopic] [--since <ISO time>] [--dry-run]` reads
  the whole topic (no consumer group, nothing committed), selects envelopes, and re-publishes
  each original key and value to its original topic. It's safe to run more than once: writes
  are idempotent upserts (ADR-0009), and a record that still can't be processed simply
  becomes a dead letter again.
- **Viewing: a Dead letters page in `read-api`** (ADR-0043), at
  `http://localhost:8080/dead-letters.html`, with `GET /api/dead-letters?topic=&limit=`
  behind it:
  - The newest dead letters, newest first, with their source, offset, key, error, the
    original record, and the stack trace.
  - The total kept, and the exact replay commands to copy.
  - "Born Today" links to it, and shows the count **in red when it isn't zero**.
  - It follows `read-api`'s layers: a `DeadLetterReader` port; a Kafka adapter that reads
    only each partition's last records, with its own short-lived consumer and no group, so
    nothing is committed and the pipeline is unaffected; and a `DeadLetterService`.
  - **Read-only, like the rest of the API.** Replay is a command shown on the page, never an
    HTTP call. If Kafka can't be read, the endpoint answers 503 and the page says so.
- **Alerting** (ADR-0020's "any non-zero rate alerts") waits for metrics (ADR-0023). Until
  then, each dead letter is logged at `ERROR`, and the red count on "Born Today" makes them
  visible.

## Consequences

### Positive

- **No silent loss anywhere:** every record is processed, retried, or kept with its payload
  and error for 30 days. Architecture §7.2's one deliberate exception is closed.
- **Diagnosis without the logs:** the envelope carries the raw record and the exception.
- **Recovery is a command:** fix the bug, deploy, then run `DeadLetterReplayer --dry-run`,
  then without it.
- **Verified end to end:** stage 9 of the CI check publishes a malformed record to
  `NewsTopic` and waits for its envelope in `DeadLetterTopic`. It checks the original key,
  value and topic, and that `news-matcher` reported skipping it and carried on.

### Negative

- **Each consumer now also runs a Kafka producer,** used only when something goes wrong.
- **A dead-letter topic nobody reads is still a slow loss.** Without metrics and alerts
  (ADR-0023), noticing depends on someone looking at the topic or the logs.
- **Replay re-publishes to the original topic, so every consumer of that topic sees the
  record again.** That's harmless with idempotent writes, but it's not a targeted retry for
  one consumer.

### Neutral

- If the dead-letter topic is unavailable, the affected partition pauses like it would for
  a Cassandra outage. That's a deliberate choice: availability is given up rather than data.
- A tombstone in `NewsTopic` (which has none today) would be dead-lettered by `NewsMatcher`
  as unprocessable. `ActorTopic` tombstones are handled (ADR-0042).

## Verification

- `CommitAfterWriteLoopTest`:
  - an unprocessable record is sent to the dead letters, then committed past;
  - if storing the dead letter fails, the record isn't committed past, and it's retried and
    stored on the next poll;
  - the existing transient-failure tests still pass.
- `KafkaDeadLettersTest`:
  - the envelope keeps the original verbatim, with its topic, partition, offset, key and
    exception;
  - it's keyed like the original;
  - a failed send is reported;
  - tombstones and keyless records are enveloped too;
  - the stack trace is capped.
- `DeadLetterReplayerTest`: selection by topic and failure time; the original record is
  replayed verbatim to its topic.
- `read-api`:
  - `DeadLetterServiceTest`: newest first, the topic filter's window, the limit.
  - `KafkaDeadLetterReaderTest` (Kafka's `MockConsumer`): only the newest records are read,
    the retained total is right, unreadable envelopes are skipped, a missing or empty topic
    is empty, and Kafka failures become "unavailable".
  - `DeadLetterControllerTest`: JSON shape, the filter, 400s, 503 when Kafka is down,
    read-only, and the page served without `.innerHTML` (record text is untrusted).
- End-to-end stage 9 (above): it also checks that `/api/dead-letters` shows the poison
  record and that the page is served. Checked locally against a fake Docker for both a
  passing and a failing run.
