# ADR-0030: Migrate to the DataStax Java Driver 4.x

- **Status:** Proposed — **not implemented**
- **Date:** 2026-09-28
- **Deciders:** Mehdi SAOUDI
- **Supersedes (on implementation):** —
- **Related:** [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md), [ADR-0029](0029-java-21-and-dependency-refresh.md), [ADR-0022](0022-read-api-over-cassandra.md)

## Context

`stream-processor` depends on `com.datastax.cassandra:cassandra-driver-core` (and
`-mapping`, `-extras`) at **3.11.5** — the last release of DataStax's legacy driver line,
itself years old and no longer receiving updates. The current, maintained driver is
`com.datastax.oss:java-driver-core` 4.x, already the assumed target in
[ADR-0022](0022-read-api-over-cassandra.md)'s proposed read API.

[ADR-0029](0029-java-21-and-dependency-refresh.md) deliberately did not bump this
dependency alongside the other version refreshes, for a specific reason: the jump from
3.x to 4.x is not a version bump, it's a different driver with a different API —
`Cluster`/`Session` become `CqlSession`, `Cluster.builder()` becomes
`CqlSession.builder()`, exception types differ, and the async/execution model changed.
Every class that touches Cassandra would need rewriting, not just recompiling:
`CassandraConnector`, `KeyspaceCreator`, `TableCreator`, `CsvDataLoader`, and both
consumers (`ActorConsumer`, `NewsConsumer`).

Two things make this worth doing eventually rather than never:

- The 3.x driver is unmaintained. It happens to still work correctly on Java 21 — verified
  directly as part of [ADR-0029](0029-java-21-and-dependency-refresh.md)'s smoke test —
  but "still works today" is not the same guarantee as "maintained."
- [ADR-0022](0022-read-api-over-cassandra.md) already assumes the 4.x driver
  (`spring-boot-starter-data-cassandra` pulls it in transitively). Migrating now means one
  driver version across the whole system once a read API exists; migrating later means
  running two different Cassandra driver majors side by side for a while.

Nothing about the confirmed personal, non-commercial scope of this project makes this
migration *necessary* — the 3.x driver is not currently broken. This is a currency and
consistency decision, not a correctness fix, which is why it's recorded here as proposed
rather than done alongside ADR-0029.

## Decision

Migrate `stream-processor` from `cassandra-driver-core/mapping/extras:3.11.5` to
`com.datastax.oss:java-driver-core:4.x` (a single artifact — the 4.x line does not split
core/mapping/extras the same way).

**What changes, concretely:**

- `CassandraConnector`: `Cluster.builder().addContactPoint(host).withPort(port).build()`
  → `CqlSession.builder().addContactPoint(new InetSocketAddress(host, port)).withLocalDatacenter(dc).build()`.
  The 4.x driver requires a local datacenter name even for a single-node dev cluster —
  a new required config value.
- `KeyspaceCreator`, `TableCreator`, `CsvDataLoader`: `session.execute(String)` stays
  similar in shape; `PreparedStatement`/`BoundStatement` construction and binding syntax
  differ slightly (`session.prepare(SimpleStatement)` vs. the 3.x `session.prepare(String)`).
- `ActorConsumer`, `NewsConsumer`: same prepared-statement/bind/execute shape as above,
  applied to the plain-consumer rewrite from [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md).
- Exception handling: `NoHostAvailableException` and friends have direct 4.x equivalents
  under a different package (`com.datastax.oss.driver.api.core`), so every `catch` clause
  touching driver exceptions needs its import and possibly its type updated.

## Consequences

### Positive

- Removes the last unmaintained major dependency in the repository after
  [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md) and
  [ADR-0029](0029-java-21-and-dependency-refresh.md) already removed Spark and refreshed
  everything else.
- **One driver version across the whole system** once [ADR-0022](0022-read-api-over-cassandra.md)'s
  read API exists — avoids running 3.x here and 4.x there simultaneously.
- The 4.x driver's async-first API (`CompletionStage`-based) is a better fit if
  [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md)'s per-record synchronous
  `commitSync()` pattern is ever revisited for throughput — not required now, but it
  removes a future obstacle.

### Negative

- **Every Cassandra-touching class needs rewriting**, not recompiling — a genuine,
  multi-file change with real regression risk given there are no tests
  ([architecture.md §12](../architecture.md#12-known-limitations)) to catch a mistake in
  the rewrite.
- **The 4.x driver requires a local datacenter name.** For a single-node dev setup this
  is usually `datacenter1`, but it's a new required piece of configuration that didn't
  exist before — a small but real setup change for anyone running this project.
- **No functional problem is being fixed.** The 3.x driver works correctly today
  (verified on Java 21 in ADR-0029) — this ADR trades working code for currency and
  future consistency, which is a real cost with a soft, not urgent, benefit.
- Timing risk: if attempted at the same time as [ADR-0027](0027-tmdb-as-sole-data-provider.md)'s
  schema changes (`tmdb_id`, day-precision `birthday`) or
  [ADR-0028](0028-general-news-api-with-inline-relevance-agent.md)'s new `news` columns,
  the driver rewrite and the schema rewrite would be easy to conflate in review. Better
  done before or clearly after those, not interleaved.

### Neutral

- `cassandra-driver-mapping` and `cassandra-driver-extras` (object-mapping and UDT
  helpers) have no direct equivalent split in 4.x — the mapper is now a separate,
  optional annotation-processor-based module (`java-driver-mapper-runtime`), only worth
  adding if object mapping is actually used, which it currently isn't (all Cassandra
  access here is hand-written CQL via prepared statements).

## Alternatives considered

### Do nothing — keep the 3.x driver indefinitely

Legitimate given the confirmed personal scope and the fact that it currently works.
Rejected as the permanent answer only because it blocks a clean story once
[ADR-0022](0022-read-api-over-cassandra.md) exists, and because "unmaintained forever" is
a worse position to be found in later than a scheduled migration now. Not rejected as a
*near-term* choice — there's no urgency.

### Migrate alongside ADR-0027/0028's schema changes in one combined pass

Fewer total PRs. Rejected in the Negative section above — conflating a driver-API rewrite
with a data-model rewrite makes either mistake harder to isolate during review.

### Wait until ADR-0022 (the read API) actually needs it

Defers the work until it's load-bearing rather than speculative. Reasonable, and arguably
the most defensible sequencing — but it means `stream-processor` and the future API module
would run two different driver majors side by side in the meantime, which is exactly the
inconsistency this ADR exists to avoid. A judgement call either way; recorded as Proposed
rather than urgent.

## Verification (once implemented)

- No `com.datastax.cassandra` dependency remains in `stream-processor/pom.xml`; only
  `com.datastax.oss:java-driver-core`.
- `CassandraConnector` uses `CqlSession`, not `Cluster`/`Session`.
- A local-datacenter config value exists and is documented in `config.properties` and the
  README.
- **Acceptance test:** the same restart/replay test proposed in
  [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md#verification) still passes
  after the driver swap — the migration should not change delivery semantics, only the
  client library underneath them.

## Notes

Not urgent. The right trigger to actually do this is either [ADR-0022](0022-read-api-over-cassandra.md)
landing (which pulls in the 4.x driver transitively anyway) or a specific need the 3.x
driver can't meet — whichever comes first.