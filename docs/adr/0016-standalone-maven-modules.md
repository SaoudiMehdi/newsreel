# ADR-0016: Two standalone Maven modules, no parent POM

- **Status:** Accepted
- **Date:** 2026-09-27 (retrospective — decision made during initial development)
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0006](0006-spark-streaming-dstream-api.md), [ADR-0005](0005-json-wire-format.md), [ADR-0024](0024-parent-pom-and-shared-module.md) (proposed replacement)

## Context

The repository holds two deployables with genuinely incompatible dependency graphs:

| | `kafka-producer` | `stream-processor` |
|---|---|---|
| Kafka client | `kafka-clients:3.7.0` | `kafka_2.10:0.8.2.1` |
| Scala suffix | none | `_2.10` |
| Framework | none | Spark 1.6.2 |
| SLF4J binding | `logback-classic:1.5.6` | `slf4j-simple:1.7.36` |
| SLF4J API | 2.0.13 | 1.7.36 |
| JSON | Jackson 2.17.2 + `org.json` | `org.json:20240303` |

This is not accidental divergence — it is the direct consequence of
[ADR-0006](0006-spark-streaming-dstream-api.md). Spark 1.6 drags in Scala 2.10, a Kafka 0.8
client, an SLF4J 1.7 log4j binding, and its own Jackson and Guava versions. The producer, free
of Spark, uses current versions of everything.

The standard Maven answer is a parent POM with `<dependencyManagement>` pinning versions once.
But `dependencyManagement` pins a version for *all* children, and here the two modules need
*different* versions of the same coordinates — SLF4J API 1.7 versus 2.0, and two mutually
exclusive Kafka clients. Any managed version would be wrong for one module. Making it work
means per-module overrides for most managed entries, which is `dependencyManagement` doing
nothing useful while adding indirection.

There was also a sequencing reality: the modules were built one at a time, each starting life
as its own IntelliJ project. The `.idea/` directories at the repository root *and* inside both
modules are the fossil record of that.

## Decision

Keep **two independent Maven projects**, each with a complete standalone `pom.xml` under
`groupId projet.stdt`, version `1.0-SNAPSHOT`. No root `pom.xml`, no `<modules>`, no
`<parent>`, no shared module.

Each module is built and run from its own directory:

```bash
cd kafka-producer  && mvn clean package
cd ../stream-processor && mvn clean package
```

Accept the consequence that anything shared is **duplicated by copy**: `AppConfig`, the
domain models, and the CSV resources.

## Consequences

### Positive

- **No dependency-convergence fight.** Each module resolves its own tree without
  `<exclusions>` gymnastics or fighting a parent's managed versions. Given the Spark 1.6
  constraint, this is the difference between a build that works and one that needs constant
  attention.
- **Complete dependency isolation.** A Spark-transitive Guava or Jackson version cannot leak
  into the producer's classpath.
- **Each module's POM is self-describing.** Every version is visible in one file with no
  inheritance to trace — genuinely easier to read than a parent/child split.
- **Independent build and release cadence**, matching the fact that they are independent
  deployables communicating only through Kafka.

### Negative

- **`AppConfig` is duplicated.** `util.AppConfig` and `config.AppConfig` are behaviourally
  identical, in different packages, in different modules. A fix to one — for instance making
  `getInt` fall back to its default on a malformed value, or adding env-var override
  ([ADR-0013](0013-env-vars-for-secrets.md)) — does not reach the other, and nothing signals
  that it should.
- **The wire contract has no shared definition.** The producer's `util.News.jsonAsString()`
  writes field names that `NewsStreamConsumer` reads as string literals in a different module.
  Nothing connects them — not a shared constant, not a type, not a test. A rename compiles
  cleanly on both sides and fails at runtime, per record, silently
  ([ADR-0005](0005-json-wire-format.md)). **This is the most expensive consequence**, because
  it converts a refactor into a data-loss incident.
- **Domain models exist only on the producer side.** `Actor`, `Movie`, `News` are producer
  classes; the consumer re-derives the same structure through positional `JSONObject`
  `getString()` calls. Two representations of one concept, neither authoritative.
- **CSV resources are duplicated** across both modules and have already diverged — the
  producer carries an extra `mostPopularCelebs2.csv`
  ([ADR-0012](0012-csv-local-cache-tier.md)).
- **No single build command.** CI, if added, needs two invocations with two working
  directories. `mvn clean install` at the root does nothing.
- **Versions drift silently.** OpenCSV is 5.9 in both, JUnit 4.13.2 in both — today, by
  coincidence rather than by mechanism.
- **Three `.idea/` directories** (root plus both modules), all committed, describing three
  overlapping project definitions.

### Neutral

- Both modules share `groupId` and `version`, so they *look* like a multi-module build without
  being one — mildly misleading.
- Neither declares a `<parent>`, so both inherit Maven's super-POM directly.
- Java 8 target in both, which is forced by Spark 1.6 in one and merely matched in the other.

## Alternatives considered

### Parent POM with `dependencyManagement`

The conventional structure. Rejected for the concrete reason in the context: the two modules
need *different versions of the same coordinates* (SLF4J 1.7 vs 2.0, Kafka 0.8 vs 3.7), so
every useful managed version would have to be overridden in one child. That is
`dependencyManagement` providing indirection without control.

Worth being precise about what a parent *would* still buy even without managing those
conflicts: one build command, shared plugin configuration, shared `java.version` and encoding
properties, and a place to hang a `common` module. Those are real, and they are why
[ADR-0024](0024-parent-pom-and-shared-module.md) proposes revisiting this — with
`dependencyManagement` limited to the genuinely shared dependencies (OpenCSV, JUnit) and the
conflicting ones left to the modules.

### A shared `common` module for models and config

Would fix the wire contract and the `AppConfig` duplication — the two worst consequences.
Rejected *at the time* because `common` would be a dependency of both, so its own transitive
dependencies (`org.json`, SLF4J) would land on both classpaths, and the SLF4J API version
conflict makes that non-trivial. Solvable with `provided` scope and a minimal API surface;
deferred rather than dismissed.

### Single module containing everything

One POM, one JAR, no duplication. Rejected outright: it would put Spark 1.6 with Scala 2.10
and the Kafka 0.8 client on the same classpath as `kafka-clients:3.7.0`. Those cannot coexist —
overlapping `kafka.*` packages with incompatible APIs.

### Gradle

Handles divergent dependency graphs per subproject more gracefully than Maven, with real
configuration isolation. Rejected on familiarity and because Maven was already in place.

## Verification

- No `pom.xml` at the repository root; no `<modules>` or `<parent>` in either module POM.
- `util/AppConfig.java` and `config/AppConfig.java` — same logic, different packages.
- `Actor`, `Movie`, `News`, `SimpleDate` exist only under `kafka-producer`.
- README build instructions require two `cd` steps.
- Three committed `.idea/` directories.

## Notes

The duplication that actually hurts is the wire contract, not the code. Even without
restructuring the build, extracting the JSON field names into a tiny shared artifact — or
failing that, a round-trip test asserting the producer's output parses under the consumer's
field reads — would remove the data-loss failure mode.