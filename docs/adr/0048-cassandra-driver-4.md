# ADR-0048: Move the pipeline to the Cassandra Java driver 4.x

- **Status:** Accepted
- **Date:** 2026-10-07
- **Deciders:** Mehdi SAOUDI
- **Implements, with changes:** [ADR-0030](0030-datastax-driver-4-migration.md). ADR-0030 stays as written (Proposed) and is not edited.
- **Related:** [ADR-0043](0043-read-api-and-page.md) (the read API, already on 4.x), [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md) (the consumers)

## Context

`stream-processor` still used `com.datastax.cassandra:cassandra-driver-core:3.11.5`, plus
the `mapping` and `extras` artifacts, which nothing used. The 3.x line is end-of-life: no
new Cassandra features, and no security fixes. The read API already used driver 4.x,
managed by Spring Boot, so the project shipped two driver lines.

ADR-0030 planned the migration when the pipeline still had `CsvDataLoader` and
`NewsConsumer`. Both are gone (ADR-0036, ADR-0037), and two details it didn't cover turned
out to matter:

- **Statements are immutable in 4.x.** `BoundStatement.setString(...)` returns a *new*
  statement. `ActorConsumer` binds only the fields a record carries, one call at a time, so
  the 3.x pattern of calling it for its side effect still compiles but **binds nothing**:
  every actor would be written without its values.
- **The default request timeout dropped from 12 s to 2 s.** Schema changes and writes to
  the small, busy single node used by Compose and CI can exceed 2 s.

Since driver 4.18, the driver is an Apache Cassandra project, published as
`org.apache.cassandra:java-driver-core`; the Java packages are unchanged
(`com.datastax.oss.driver`).

## Decision

- **Driver:** `org.apache.cassandra:java-driver-core:4.19.3`, the version Spring Boot gives
  the read API, so the project has one driver line. The three 3.x artifacts are removed.
- **`CassandraConnector`:** opens one `CqlSession`, with two new settings:
  - `cassandra.datacenter` (default `datacenter1`, the official image's single
    datacenter), which 4.x requires;
  - `cassandra.requestTimeoutSeconds` (default `12`, the 3.x behaviour). A timeout stays a
    transient failure, retried by `CommitAfterWriteLoop`.
- **`ActorConsumer`'s upsert** is built by `upsertOf`, which keeps the statement returned
  by each `setString`. A unit test fakes the driver's immutable statement, and fails when
  any reassignment is dropped.
- **`TableCreator`** reads existing columns from `system_schema.columns` instead of the
  driver's metadata cache. The 4.x metadata API is different, and its cache refreshes
  asynchronously after DDL.
- **Transient failures** are still "any `DriverException`", now
  `com.datastax.oss.driver.api.core.DriverException`. It covers the same cases as in 3.x:
  unreachable nodes, timeouts, and a missing table (`InvalidQueryException`).

## Consequences

### Positive

- No end-of-life dependency is left in the project.
- One driver line, configured the same way (datacenter, consistency `LOCAL_ONE`) in the
  pipeline and the read API.
- Fewer artifacts: one instead of three.

### Negative

- Driver 4.x reads its defaults from a `reference.conf` inside the jar. Tuning beyond the
  two settings above means a programmatic option in `CassandraConnector`, or an
  `application.conf`.
- The immutable-statement trap stays possible in future code. The test covers the
  existing upsert, not new statements.

### Neutral

- No data or schema change: the same tables, keys and CQL.
- `cassandra.datacenter` must match the cluster's datacenter if it's ever changed from the
  default.

## Verification

- `mvn clean install` passes. `ActorConsumerUpsertTest` checks that every carried field is
  bound and missing ones are left unset. With one reassignment deliberately removed, it
  fails.
- No `com.datastax.driver` (3.x) import remains.
- End to end (CI): `schema-init` creates the schema, `actor-consumer` loads ~83k actors,
  `news-matcher` writes matches, and the tombstone removal and dead-letter stages pass on
  the 4.x driver.
