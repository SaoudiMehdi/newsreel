# ADR-0022: Expose a read API over Cassandra

- **Status:** Proposed — **not implemented**
- **Date:** 2026-09-27
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0008](0008-cassandra-query-first-data-model.md), [ADR-0018](0018-migrate-to-structured-streaming.md), [ADR-0023](0023-observability-stack.md)

## Context

The pipeline currently ends at Cassandra. There is no way to read the data except `cqlsh` or a
CQL driver, which has three consequences.

**The system has no observable output.** A pipeline whose result can only be seen by opening a
database shell is hard to demonstrate and hard to believe. For a project whose point is that it
works end to end, the last mile is missing.

**Type coercion is duplicated by every reader, forever.** Every column is `text`
([ADR-0008](0008-cassandra-query-first-data-model.md)) — ratings, dates, rankings, running
times — deliberately, so that upstream format drift cannot break ingestion. But that decision
explicitly deferred parsing to read time, and "read time" currently means "in every client,
independently". Two clients will disagree about what `"N/A"` means for a rating. The right
resolution to all-`text` storage was never typed columns; it was **a single typed read view**,
and that view does not exist.

**The data model's gap is invisible.** `newsTable` is partitioned by article `id` only, so
"latest news for actor X" — the system's most obvious query — requires a full scan. Nothing
currently exercises that query, so nothing surfaces the problem.

There is a sequencing consideration. An API is the first thing that would expose the restart
gap ([architecture §7.2](../architecture.md#72-where-the-guarantee-breaks-restart)) to a real
consumer: today missing records are invisible, but a user asking for today's news and getting a
hole will notice. Building the API before fixing that means shipping a visible bug.

## Decision

Add a **Spring Boot 3.x read-only REST API** as a third module, `imdb-api`.

**Endpoints** — each mapping to exactly one Cassandra partition read, so the API cannot express
a query the data model does not support:

| Method | Path | Table | Notes |
|---|---|---|---|
| GET | `/api/actors/{idActor}` | `actors` | Point read |
| GET | `/api/actors/{idActor}/movies` | `actorMovies` | Partition scan, clustered |
| GET | `/api/actors/{idActor}/news` | `news_by_actor` | **Requires the new table** |
| GET | `/api/movies/{idMovie}` | `movies` | Point read |
| GET | `/api/movies/top-rated` | `topRatedMovies` | Paginated |
| GET | `/api/news/{id}` | `newsTable` | Point read |
| GET | `/actuator/health` | — | Liveness + Cassandra check |
| GET | `/actuator/prometheus` | — | Micrometer ([ADR-0023](0023-observability-stack.md)) |

**Stack:** Spring Boot 3.x on Java 17, `spring-boot-starter-data-cassandra` (DataStax driver
4.x), `spring-boot-starter-actuator`, Micrometer with the Prometheus registry, springdoc-openapi
for generated documentation.

**Typed DTOs are the core of this decision.** The API is the one place `text` becomes typed, and
coercion failures degrade to `null` rather than propagating:

```java
public record MovieDto(
    String idMovie,
    String title,
    BigDecimal rating,       // parsed from text; null when unparseable
    LocalDate releaseDate,   // parsed from text; null when partial (e.g. "1994")
    Integer runningTimeMinutes
) {}
```

A parse failure is logged with the offending value and surfaced as `null` plus a
`dataQuality` note on the response — never a 500. The store keeps whatever the upstream sent;
the API presents what it can.

**Prerequisite, not optional:** add `news_by_actor`
([ADR-0008](0008-cassandra-query-first-data-model.md)) and dual-write it from
`NewsStreamConsumer`, plus a backfill for existing rows. `/api/actors/{id}/news` must not be
implemented as a filtered full scan.

**Read-only.** No POST, PUT or DELETE. Writes belong to the pipeline; an API that can write
would create a second path into the serving store with different semantics and break the
idempotent-upsert invariant ([ADR-0009](0009-at-least-once-with-idempotent-upserts.md)).

**Consistency:** `LOCAL_ONE` reads, which is honest at RF=1 and correct for eventually-consistent
serving data.

## Consequences

### Positive

- **The pipeline gains a visible output.** `curl /api/actors/nm0000158` demonstrates the whole
  system in one line.
- **Type coercion happens exactly once.** This is what
  [ADR-0008](0008-cassandra-query-first-data-model.md) was implicitly waiting for: drift-tolerant
  storage *and* typed reads, with the coercion in one auditable place instead of in every client.
- **Coercion failures become measurable.** A counter on parse failures turns silent upstream
  drift into a metric — the only mechanism the system would have for noticing the API changed
  shape.
- **Forces `news_by_actor` to exist**, closing the data model's real gap by making it a
  prerequisite rather than a wish.
- **Endpoints constrain queries to partition reads**, so the API cannot grow a scan by accident.
- **Actuator gives health and metrics for free**, feeding [ADR-0023](0023-observability-stack.md).
- OpenAPI documentation is generated rather than written, so it cannot drift.

### Negative

- **A third module and a third deployable.** Non-trivial addition to a repository whose build
  is already two disconnected Maven projects ([ADR-0016](0016-standalone-maven-modules.md)) —
  argues for [ADR-0024](0024-parent-pom-and-shared-module.md) first.
- **It exposes the restart gap to real users.** Missing records are currently invisible; an API
  makes them a visible hole. **[ADR-0018](0018-migrate-to-structured-streaming.md), or at least
  the `getOrCreate` stopgap, should land first** — otherwise this ships a user-facing bug.
- **Spring Boot 3 needs Java 17**, while `stream-processor` is stuck on 8
  ([ADR-0006](0006-spark-streaming-dstream-api.md)). A three-way JDK split across modules, with
  the CI complexity that implies.
- **RF=1 means the API inherits a single point of failure.** It will report healthy and serve
  errors when the one Cassandra node is down.
- **No authentication, rate limiting or CORS policy** in this proposal. Fine for local use,
  unacceptable if ever exposed — and an unauthenticated read API over a public port is exactly
  the sort of thing that gets deployed "temporarily".
- **`news_by_actor` requires dual writes with no transaction.** A failure between the two writes
  leaves the tables divergent, and nothing reconciles them — denormalisation's standard cost
  ([ADR-0008](0008-cassandra-query-first-data-model.md)), newly incurred.
- **A backfill is needed** for existing `newsTable` rows, and it must be written and run.
- **Pagination over Cassandra needs driver paging state**, not offset arithmetic. Easy to get
  wrong for `/movies/top-rated`.
- **The DTO layer duplicates the schema a fourth time** — after the producer model, the consumer
  field reads, and the CQL DDL. [ADR-0019](0019-avro-and-schema-registry.md) would reduce this
  to two.

### Neutral

- Read-only means no `@Transactional`, no validation, no optimistic locking — a genuinely simple
  service.
- Spring Data Cassandra brings the 4.x driver, aligning with
  [ADR-0018](0018-migrate-to-structured-streaming.md)'s target and away from `stream-processor`'s
  3.11.5.
- The API is stateless and horizontally scalable, unlike every other component here.

## Alternatives considered

### GraphQL instead of REST

Lets clients request exactly the fields they need. Rejected as actively wrong for Cassandra:
GraphQL's strength is flexible, nested, client-driven queries, and Cassandra's constraint is
that only pre-modelled partition reads are efficient. It would invite queries the data model
cannot serve.

### Expose Cassandra directly to clients

Zero work. Rejected: clients get no typing, no contract, no validation, and full write access,
and every client reimplements coercion — the problem this exists to solve.

### A thin serverless function per endpoint

Less infrastructure than a Spring service. Rejected on connection management — Cassandra
sessions are expensive and long-lived, which fits poorly with per-invocation lifecycles.

### A BI tool or notebook over Cassandra

Would demonstrate the data with no code. Genuinely the cheapest way to make output visible, and
worth doing in the meantime. Rejected as the end state: no typed contract, no programmatic
consumer, no health or metrics.

### Materialise a typed read model in a second store

Project into PostgreSQL for typed ad-hoc querying. Rejected — a second store and a second
consistency problem to avoid writing one parsing layer.

## Verification (once implemented)

- `imdb-api` module with Spring Boot 3.x on Java 17.
- `news_by_actor` in `TableCreator`, dual-written by `NewsStreamConsumer`, backfill script
  present.
- DTOs are `record` types with parsed types; no `text` passthrough for a numeric or date field.
- No write endpoints; `/actuator/health` reports Cassandra.
- **Acceptance test:** `/api/actors/{id}/news` executes a single-partition read — verified by
  query trace, not response time.