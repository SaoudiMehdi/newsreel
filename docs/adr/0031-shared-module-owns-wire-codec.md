# ADR-0031: Implement ADR-0024 with parent-managed versions and a codec-owning shared module

- **Status:** Accepted
- **Date:** 2026-09-28
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0024](0024-parent-pom-and-shared-module.md) (amended by this record), [ADR-0016](0016-standalone-maven-modules.md), [ADR-0005](0005-json-wire-format.md), [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md), [ADR-0029](0029-java-21-and-dependency-refresh.md)

## Context

[ADR-0024](0024-parent-pom-and-shared-module.md) proposed a parent POM and a shared
`imdb-common` module to replace the standalone modules of
[ADR-0016](0016-standalone-maven-modules.md). It was written while the processor still ran
Spark 1.6, and two of its constraints were there only to contain that module's dependency
conflict (SLF4J 1.7 vs 2.0, `kafka_2.10:0.8.2.1` vs `kafka-clients`):

1. **Scoped `dependencyManagement`.** The parent manages only uncontested versions
   (OpenCSV, JUnit, plugins) and leaves SLF4J, Kafka and Jackson to the modules.
2. **A JDK-only `imdb-common`.** No `org.json` or any other library. Models expose plain
   accessors, and each module writes its own serialiser against shared field-name
   constants.

By the time ADR-0024 was implemented, [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md)
had removed Spark and [ADR-0029](0029-java-21-and-dependency-refresh.md) had put both
modules on identical versions of every shared dependency. The conflict behind both
constraints no longer exists.

Constraint 2 also limits what ADR-0024 can deliver. With a serialiser in each module, the
producer's writer and the consumers' reader are still two implementations that happen to
use the same constants. ADR-0024's round-trip test, which lives in `imdb-common`, could
only test reimplementations of them, not the real code.

## Decision

**Implement ADR-0024 with both constraints lifted: the parent POM manages every dependency
version, and `imdb-common` owns the Kafka JSON codec, with `org.json` as its single
dependency.**

- **Root `pom.xml`:** `<dependencyManagement>` covers every dependency and `imdb-common`,
  `<pluginManagement>` covers compiler, surefire and exec, and `maven.compiler.release=21`
  is set once. Module POMs declare dependencies without versions.
- **`imdb-common`:**
  - `model/Actor` and `model/News` carry `toJson()` (the producer publishes with it) and
    `static fromJson(String)` (`ActorConsumer` / `NewsConsumer` parse with it). The
    consumers contain no field-name literals.
  - `contract/ActorFields` and `contract/NewsFields` hold the field names, used only by
    the codec.
  - `contract/Topics` resolves `kafka.topic.actor` / `kafka.topic.news` with one shared
    default each.
  - `config/AppConfig` is the only copy.
- **Only wire models move.** `Movie` and `SimpleDate` stay in the producer's `util`
  package, because they never go over Kafka. This follows ADR-0024's own rule of "only
  what both sides must agree on".
- **`WireFormatTest`** round-trips both models through the real codec. It also pins the
  literal field names, which replaces ADR-0024's acceptance test (see **Verification**).
- **IntelliJ config** is consolidated into the root `.idea/`. The per-module `.idea/`
  directories are deleted, and the files IntelliJ regenerates on Maven import are ignored.

## Consequences

### Positive

- **The producer and the consumers run the same serialisation code**, which is stronger
  than both sides referencing shared constants. A field rename cannot leave the two sides
  disagreeing.
- **The round-trip test exercises the real writer and the real reader.**
- **One place for versions.** ADR-0024's warning that a contributor "will try to tidy
  SLF4J into the parent and break the processor" no longer applies; that is now the
  design.
- **Fewer files than ADR-0024's version**, which needed a serialiser per module.

### Negative

- **`imdb-common` has a third-party dependency.** Every module inherits the managed
  `org.json` version. This is harmless today because both sides already used it, but a
  module that ever needed a different `org.json` would hit exactly the conflict ADR-0016
  described.
- **Renaming a constant no longer breaks a deployable's build.** The constants are used
  only inside the codec, so a rename breaks `imdb-common` itself. The risky change is now
  a constant's *value*. Both sides would still agree with each other, but records already
  on the topic, or a producer still running the old build, would stop parsing. Only the
  golden test guards against that.
- **The models are no longer pure data.** They know their wire format. Moving to Avro
  ([ADR-0019](0019-avro-and-schema-registry.md)) would replace the codec rather than sit
  beside it.

### Neutral

- ADR-0024's other consequences hold unchanged: `imdb-common` is a coupling point, and a
  root `mvn install` builds every module.
- Each module can still be built from its own directory once `imdb-common` is installed
  in the local repository.
- `kafka-producer` now declares `org.json` directly. Before, it arrived only transitively
  through unirest, at a 2016 version.

## Alternatives considered

### Implement ADR-0024 exactly as written

This is buildable, and a field rename would still become a compile error. Rejected because
both constraints protect against a conflict that no longer exists, and they cost the
real-code round-trip test and an extra serialiser per module.

### Lift only the version constraint

This means the parent manages everything, but `imdb-common` stays JDK-only with a
serialiser in each module. It is a smaller deviation from ADR-0024. Rejected because
keeping `org.json` out of the shared module gains nothing once there is no version conflict
to protect against.

### Jackson data binding in `imdb-common`

Jackson could map the models without hand-written codec methods. Rejected: the consumers
only use `org.json`, and the producer declares Jackson but never uses it. Choosing Jackson
would mean moving both sides onto a library neither actually relies on.

## Verification

- Root `pom.xml` has `packaging=pom` and three `<modules>`; module POMs carry no
  `<version>` on dependencies.
- `imdb-common/pom.xml` depends only on `org.json` (plus JUnit at test scope).
- `ActorConsumer` / `NewsConsumer` call `Actor.fromJson` / `News.fromJson`; there are no
  JSON field-name literals in `stream-processor`.
- `mvn clean install` at the root builds all modules and runs `WireFormatTest`.
- **Acceptance test:** changing `NewsFields.ID_ACTOR` to `"idActor"` fails the build in
  `imdb-common`. Checked when this record was written.

## Notes

This record exists because ADRs in this repository are never edited after the fact. ADR-0024
still reads as proposed, with its original constraints. This record describes what was
actually built and why it differs.
