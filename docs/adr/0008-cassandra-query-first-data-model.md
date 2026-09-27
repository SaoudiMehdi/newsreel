# ADR-0008: Cassandra with a query-first, all-`text` data model

- **Status:** Accepted
- **Date:** 2026-09-27 (retrospective — decision made during initial development)
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0009](0009-at-least-once-with-idempotent-upserts.md), [ADR-0005](0005-json-wire-format.md), [ADR-0012](0012-csv-local-cache-tier.md)

## Context

The serving layer has to satisfy two requirements that pull in opposite directions from a
relational default.

**Write pattern.** A stream of independent upserts keyed by an immutable IMDb identifier
(`nm…` for people, `tt…` for titles), arriving at-least-once with possible replays. There
are no multi-row transactions, no read-modify-write, and no uniqueness constraints beyond
the identifier itself.

**Read pattern.** Overwhelmingly "give me everything about this ID". Actor profile by
`idActor`. Filmography for an actor. Movie metadata by `idMovie`. Almost no ad-hoc
querying, no joins, no aggregation at read time.

That combination is Cassandra's designed-for case. It is also worth being explicit about
what is *not* required: there is no need for referential integrity enforcement (the IDs are
externally assigned and stable), no need for ACID across entities, and no analytical
workload.

A second, separate question is column typing. The upstream API returns values whose shapes
are not guaranteed: ratings arrive as `"8.7"` or occasionally absent, `releaseDate` has
appeared as both `1994-09-23` and `1994`, running times are sometimes minutes and
sometimes null, and `ranking` is a positional integer rendered as a string in CSV. There
is no contract, and the API can change shape without notice.

If the ingestion path parses these into typed columns, then an upstream format change
becomes an **ingestion failure** — the record is rejected, logged, and dropped
([ADR-0005](0005-json-wire-format.md)). Under a design whose whole premise is that fetched
data is expensive and must not be lost, converting a cosmetic format drift into data loss
is the wrong trade.

## Decision

Use **Apache Cassandra** as the serving store, with keyspace `imdb_keyspace2`, a
**query-first denormalised table design**, and **every column typed `text`**.

```
CREATE KEYSPACE imdb_keyspace2 WITH
  replication = {'class':'SimpleStrategy','replication_factor':1};
```

| Table | Partition key | Clustering | Query served |
|---|---|---|---|
| `actors` | `idActor` | — | Actor profile by ID |
| `movies` | `idMovie` | — | Movie metadata by ID |
| `topRatedMovies` | `idMovie` | — | Top-250 ranking for a movie |
| `actorMovies` | `idActor` | `idMovie` | Filmography for an actor |
| `newsTable` | `id` | — | Article by ID |

DDL is `CREATE TABLE IF NOT EXISTS`, applied idempotently by
`cassandra.SchemaInitializer` → `TableCreator`. Writes are prepared statements bound
per record. Parsing and coercion are the reader's responsibility.

## Consequences

### Positive

- **Writes are unconditional upserts on the primary key.** No read-before-write, no
  constraint checks, no contention. This is what makes at-least-once delivery safe
  ([ADR-0009](0009-at-least-once-with-idempotent-upserts.md)) — the correctness of the
  entire pipeline rests on this property.
- **Point reads touch one partition**, so serving latency is a single-digit-millisecond
  local lookup and stays flat as the table grows.
- **Ingestion is immune to upstream format drift.** A rating that arrives as `"N/A"`, a
  date that loses its day component, a running time that becomes null — all store
  successfully. The data is captured and can be re-interpreted later. Under
  [ADR-0002](0002-kappa-architecture.md) that matters: the record cannot be re-fetched.
- **Idempotent DDL** makes `SchemaInitializer` safe to re-run, which matters with no
  migration tooling.
- Scaling out is a replication-strategy change, not a re-architecture.

### Negative

- **Type safety is pushed to every reader, forever.** `rating` cannot be compared or
  sorted server-side. `publishTime` cannot be range-queried. Every consumer reimplements
  parsing, and they will disagree about edge cases. This is the real cost, and it grows
  with the number of readers.
- **`newsTable` does not serve the system's most obvious query.** "Latest news for actor X"
  requires a full scan, because the table is partitioned by article `id` only. A
  query-first model demands a second table:
  ```sql
  CREATE TABLE news_by_actor (
      id_actor text, publishTime text, id text,
      head text, link text, common_words text,
      PRIMARY KEY (id_actor, publishTime, id)
  ) WITH CLUSTERING ORDER BY (publishTime DESC, id ASC);
  ```
  Its absence is the clearest piece of unfinished modelling work. Note that with `text`
  timestamps, the clustering order only works because ISO-8601 sorts lexicographically —
  a fragile coincidence rather than a design.
- **`SimpleStrategy` with RF=1** means no replication and a single point of data loss.
  Correct for a laptop, unacceptable anywhere else; production needs
  `NetworkTopologyStrategy` with RF≥3 and `LOCAL_QUORUM`.
- **No ad-hoc querying.** Any new access pattern needs a new table and a backfill.
- **Denormalisation duplicates data**, and nothing keeps the copies consistent. If
  `news_by_actor` is added, a failure between the two writes leaves them divergent with no
  transaction to roll back.
- Keyspace name `imdb_keyspace2` is **hardcoded in every CQL string** rather than read from
  `cassandra.keyspace` in `config.properties`, so the config key is a lie. The trailing
  `2` is a leftover from development.

### Neutral

- `actorMovies` uses a compound primary key, so `idActor` is the partition and `idMovie`
  the clustering column — the one table modelled for a collection rather than a point read.
- `CsvDataLoader` bulk-loads reference tables outside the streaming path
  ([ADR-0012](0012-csv-local-cache-tier.md)).
- All-`text` is consistent with the untyped JSON wire format
  ([ADR-0005](0005-json-wire-format.md)); the pipeline is untyped end to end, which is at
  least coherent.

## Alternatives considered

### PostgreSQL

Typed columns, real constraints, ad-hoc SQL, joins. Rejected on the write pattern: replay
safety would need `ON CONFLICT DO UPDATE` (workable) and the typed columns would turn
upstream format drift into ingestion failures (not workable, per the context above). The
read pattern also uses none of what Postgres is good at.

Worth stating plainly: at today's volume Postgres would work fine, and the "scales
horizontally" argument for Cassandra is aspirational. The load-bearing reason is
replay-safe upserts plus drift tolerance, not scale.

### Cassandra with typed columns (`decimal`, `date`, `timestamp`)

Genuinely tempting, and the standard advice. Rejected specifically because an unparseable
value from an uncontrolled upstream would become a dropped record rather than a stored one.
The right resolution is not typed ingestion columns but a **typed read view** — parse once
in the serving API ([ADR-0022](0022-read-api-over-cassandra.md)) rather than in every
consumer.

### A single wide `entities` table with a type discriminator

Fewer tables. Rejected: partition sizes become unpredictable, most columns are null for
most rows, and it discards the per-entity clustering that makes `actorMovies` work.

### MongoDB

Schema flexibility matching the JSON payloads, and ad-hoc querying. Rejected — the access
pattern is pure key-value, which is the one thing Cassandra does better, and it offers no
advantage on replay-safe writes.

## Verification

- `cassandra/KeyspaceCreator.java` — `SimpleStrategy`, RF=1.
- `cassandra/TableCreator.java` — five `CREATE TABLE IF NOT EXISTS`, every column `text`.
- Insert statements in `ActorStreamConsumer`, `NewsStreamConsumer`, `CsvDataLoader` —
  keyspace hardcoded as `imdb_keyspace2`.
- `cassandra.keyspace` in `config.properties` is declared and unused.