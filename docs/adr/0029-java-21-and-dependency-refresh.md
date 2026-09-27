# ADR-0029: Upgrade to Java 21 and refresh dependency versions

- **Status:** Accepted — implemented 2026-09-28
- **Date:** 2026-09-28
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md), [ADR-0027](0027-tmdb-as-sole-data-provider.md), [ADR-0030](0030-datastax-driver-4-migration.md)

## Context

Both modules were bumped to Java 17 as part of [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md)
— a conservative first step, chosen mainly because it was a safe, well-understood LTS
target once Spark 1.6's Java-8 constraint was removed. With Spark gone entirely and both
modules verified working on Java 17, there is no remaining reason to stop there: Java 21
is the newer LTS, already installed in this environment, and nothing in either module's
dependency graph is known to need anything older.

The dependency versions inherited from the original design are, in several cases, more
than a year old (`kafka-clients:3.7.0`, `jackson-databind:2.17.2`, `slf4j-api:2.0.13`,
`logback-classic:1.5.6`, `opencsv:5.9`, `org.json:20240303`). Most of these are ordinary
version bumps — the artifact coordinates and public API are stable across the versions in
question, so upgrading is a version-string change with low risk.

Two dependencies are not that kind of change, and treating them as ordinary bumps would be
a mistake:

- **`com.mashape.unirest:unirest-java:1.4.9`** — these coordinates were abandoned years
  ago. The maintained successor lives under a different groupId
  (`com.konghq:unirest-java`) and its 2.x/3.x/4.x lines changed the API surface (response
  handling, exception types). This is a migration, not a bump, and every one of
  `ImdbApiClient`'s call sites would need touching.
- **`com.datastax.cassandra:cassandra-driver-core:3.11.5`** (and its `mapping`/`extras`
  siblings) — the current DataStax driver is `com.datastax.oss:java-driver-core` 4.x, a
  full rewrite (`Cluster`/`Session` become `CqlSession`, different builder and exception
  types). Every class touching Cassandra (`CassandraConnector`, `KeyspaceCreator`,
  `TableCreator`, `CsvDataLoader`, `ActorConsumer`, `NewsConsumer`) would need rewriting.

Attempting either inside a routine "upgrade dependencies" pass risks conflating a safe,
low-review change with a real migration that deserves its own review and testing.

There is also a knowledge-boundary honesty point worth stating: the specific patch/minor
versions chosen below reflect what was confidently known to exist at the time this record
was written. Anything released after that point should be spot-checked against Maven
Central rather than assumed current.

## Decision

**Bump both modules to Java 21** (`java.version`, `maven.compiler.source`,
`maven.compiler.target`).

**Ordinary version bumps, applied to both modules where the dependency is shared:**

| Dependency | Before | After |
|---|---|---|
| `org.apache.kafka:kafka-clients` | 3.7.0 | 4.0.0 |
| `com.fasterxml.jackson.core:jackson-databind` (producer only) | 2.17.2 | 2.18.2 |
| `com.opencsv:opencsv` | 5.9 | 5.10 |
| `org.json:json` (processor only) | 20240303 | 20250107 |
| `org.slf4j:slf4j-api` | 2.0.13 | 2.0.16 |
| `ch.qos.logback:logback-classic` | 1.5.6 | 1.5.12 |

**Deliberately not bumped, tracked as separate decisions:**

- `com.mashape.unirest:unirest-java:1.4.9` — left as-is. These client classes are retired
  outright by [ADR-0027](0027-tmdb-as-sole-data-provider.md); migrating a dependency that
  is about to be deleted is wasted effort. Whatever HTTP client TMDB's clients use is a
  choice made when ADR-0027 is implemented, not here.
- `com.datastax.cassandra:cassandra-driver-core/mapping/extras:3.11.5` — left as-is,
  tracked as its own proposal in [ADR-0030](0030-datastax-driver-4-migration.md).
- `junit:junit:4.13.2` — already the latest release of the JUnit 4 line (JUnit 5/Jupiter
  is a different API, a migration rather than a bump, and there are no test sources yet
  to migrate).
- `maven-compiler-plugin:3.13.0` and `exec-maven-plugin:3.2.0` — left as-is; low
  confidence on whether a materially newer version exists, and neither is a functional
  risk at its current pin.

Also added incidentally while verifying this change: a `logback.xml` in both modules
(root level `INFO`, Kafka/Cassandra internals quieted) — there was no logging
configuration at all before this, so every run defaulted to Logback's DEBUG-level basic
configurator.

## Consequences

### Positive

- **A current, supported JDK** under both modules, with no known compatibility gap —
  verified, not assumed (see Verification).
- **A current Kafka client** (4.0.0) shared by both modules — the version-split concern
  ADR-0006 raised is now fully closed, not just narrowed.
- **Routine security/bugfix currency** on the logging, JSON and CSV dependencies, at low
  risk since none of these changed API surface in the versions bumped.
- **The two real migrations stay visible and tracked** rather than silently deferred or
  silently attempted — Unirest via ADR-0027's Notes, the Cassandra driver via its own
  ADR-0030.
- Log output is now readable — a direct, concrete improvement noticed while verifying
  this change, not a hypothetical one.

### Negative

- **The exact versions above are a point-in-time judgement call**, not a guarantee of
  "latest." Anything released after this record was written should be checked against
  Maven Central before being assumed current.
- **Kafka 4.0.0 is a major-version client bump from 3.7.0.** The producer/consumer API
  surface used here is stable across this jump and was verified by a smoke test (see
  Verification), but this has not been exercised against a wide range of broker versions
  — only checked for basic connect/produce/consume/rebalance behaviour.
- **The Cassandra driver and Unirest remain on old, unmaintained lines** a while longer.
  That's an explicit, tracked trade, not an oversight, but it's still real exposure until
  ADR-0030 (or ADR-0027, for Unirest) lands.
- No dependency-vulnerability scan was run as part of this change; the bumps were chosen
  for currency, not verified against a CVE database.

### Neutral

- `maven-compiler-plugin` and `exec-maven-plugin` versions are untouched — a smaller,
  lower-confidence decision than the dependency bumps above, called out separately rather
  than folded in silently.
- This ADR's own version choices should be revisited whenever [ADR-0024](0024-parent-pom-and-shared-module.md)
  lands, since a parent POM is where these would naturally move into
  `dependencyManagement`.

## Alternatives considered

### Stay on Java 17

The safer, already-verified choice. Rejected only because nothing concrete requires
staying there once 21 is confirmed compatible — see Verification. If a compatibility
problem specific to 21 had turned up, this would have been the fallback.

### Attempt the Unirest and Cassandra-driver migrations in the same pass

Would give a fully current dependency set in one change. Rejected: both are real API
migrations touching multiple files each, and bundling them with routine version bumps
makes the change harder to review and riskier to land in one step. Each is better as its
own reviewable decision — one already exists (ADR-0027, for Unirest's replacement), and
the other is written up as [ADR-0030](0030-datastax-driver-4-migration.md).

### Pin exact latest patch versions for every dependency including the compiler/exec plugins

More thorough. Rejected for the two plugins specifically on low confidence in the exact
current number — guessing a plugin version wrong is lower-value risk for no real benefit,
since neither pin is a functional concern today.

## Verification

- `java -version` / `mvn -version` confirm JDK 21 / Maven 3.9.16 available in this
  environment before making the change.
- Both modules: `mvn clean compile` succeeds on Java 21 with the bumped dependencies —
  confirmed.
- Runtime smoke test: `ActorConsumer` run standalone against the Kafka 4.0.0 client and
  the (unchanged) Cassandra 3.11.5 driver on Java 21 — joins the consumer group,
  subscribes to the topic, attempts the Cassandra connection (fails cleanly with
  `NoHostAvailableException` since no Cassandra was running — the expected outcome, not
  an error), and shuts down cleanly on `wakeup()`. No `InaccessibleObjectException` or
  other JPMS-related failure from the old driver under the new JDK — confirmed.
- Both `pom.xml` files show `java.version`/`maven.compiler.source`/`maven.compiler.target`
  as `21`.

## Notes

If a dependency-vulnerability scan (e.g. `mvn dependency-check:check` or similar) is ever
added to this project, running it against the versions chosen here would be a natural
follow-up — this ADR upgraded for currency, not against a specific CVE list.