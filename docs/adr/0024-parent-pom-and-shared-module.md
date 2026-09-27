# ADR-0024: Introduce a parent POM and a shared module

- **Status:** Proposed — **not implemented**
- **Date:** 2026-09-27
- **Deciders:** Mehdi SAOUDI
- **Supersedes (on implementation):** [ADR-0016](0016-standalone-maven-modules.md)
- **Related:** [ADR-0005](0005-json-wire-format.md), [ADR-0018](0018-migrate-to-structured-streaming.md), [ADR-0019](0019-avro-and-schema-registry.md), [ADR-0022](0022-read-api-over-cassandra.md)

## Context

[ADR-0016](0016-standalone-maven-modules.md) rejected a parent POM for a concrete reason: the
two modules need *different versions of the same coordinates* — SLF4J API 1.7 vs 2.0,
`kafka_2.10:0.8.2.1` vs `kafka-clients:3.7.0` — so `<dependencyManagement>` would pin a version
wrong for one of them. That reasoning was sound and remains sound.

But it conflated two separable things: **managing conflicting dependency versions** (which a
parent genuinely cannot help with here) and **everything else a parent provides** (one build
command, shared plugin config, and a place to hang a shared module). The rejection threw out the
second along with the first.

The costs have since accumulated:

**The wire contract has no shared definition.** The producer's `News.jsonAsString()` writes field
names that `NewsStreamConsumer` reads as string literals in a module with no dependency on it.
A rename compiles on both sides, passes the build, is accepted by the broker, and silently drops
every record ([ADR-0005](0005-json-wire-format.md)). This is the most expensive consequence of
ADR-0016 and it is a data-loss bug waiting for a refactor.

**`AppConfig` is duplicated.** `util.AppConfig` and `config.AppConfig` are behaviourally
identical. Every improvement — env-var override for
[ADR-0021](0021-docker-compose-local-environment.md), `getInt` not throwing on malformed input —
must be made twice, and nothing enforces that.

**CSV resources are duplicated and have already diverged**
([ADR-0012](0012-csv-local-cache-tier.md)).

**Three proposed decisions are blocked or made harder.**
[ADR-0019](0019-avro-and-schema-registry.md) needs somewhere to generate Avro classes both sides
depend on. [ADR-0018](0018-migrate-to-structured-streaming.md) raises the processor's JDK, and
without shared properties the three-way version split is unmanaged.
[ADR-0022](0022-read-api-over-cassandra.md) would add a third disconnected project and a fourth
copy of the schema.

**There is no single build command**, so there is nothing for CI to invoke.

## Decision

Restructure as a **Maven multi-module build with a parent POM and a shared `imdb-common`
module**, with `<dependencyManagement>` deliberately scoped to only what is genuinely shared.

```
imdb-streaming-pipeline/          (pom, packaging=pom)
├── imdb-common/                  ← new
├── kafka-producer/
├── stream-processor/
└── imdb-api/                     ← later, ADR-0022
```

**Parent POM** manages what is uncontested and leaves the conflicts alone:

```xml
<properties>
    <opencsv.version>5.9</opencsv.version>
    <junit.version>4.13.2</junit.version>
    <!-- NOT managed here: slf4j, kafka, jackson — versions differ by design (ADR-0016) -->
</properties>
<!-- Shared: compiler, surefire, shade plugin config. Each module sets its own
     maven.compiler.release: 8 for stream-processor, 17 for the others. -->
```

The point is that `dependencyManagement` covers OpenCSV, JUnit and plugin configuration —
where the modules already agree — and says nothing about SLF4J or Kafka, where they must
disagree.

**`imdb-common`** holds only what both sides must agree on, with a minimal dependency footprint:

```
imdb-common/src/main/java/com/imdb/common/
├── model/{Actor,Movie,News,SimpleDate}.java
├── contract/TopicNames.java        # field-name and topic-name constants
└── config/AppConfig.java           # one implementation
```

**Critical constraint:** `imdb-common` must depend on **nothing but the JDK**. No SLF4J (the
version conflict is real), no `org.json`, no Jackson. Models expose plain accessors; the
consuming module chooses its own JSON library. `AppConfig` uses `java.util.Properties` and
`System.getenv` only. If a shared dependency is ever unavoidable, it goes in as `provided`.
This is what makes the ADR-0016 objection not apply.

**Contract constants** are the immediate payoff:

```java
public final class NewsFields {
    public static final String ID = "id";
    public static final String BODY = "body";
    public static final String PUBLISH_TIME = "publishTime";
    public static final String ID_ACTOR = "id_actor";
}
```

Both sides reference these, so a rename is a compile error in whichever module is not updated —
converting a silent data-loss bug into a build failure without a registry, a binary format, or
any new infrastructure.

**Also included:** a round-trip test in `imdb-common` asserting that a `News` serialised by the
producer's writer parses under the consumer's field reads. This is the test that would have
caught the failure mode all along.

**Not included:** the duplicated CSVs. Resources are trickier to share than code — the producer
*writes* to its copy ([ADR-0012](0012-csv-local-cache-tier.md)) — and that belongs with the
decision to move the cache into Cassandra, not here.

## Consequences

### Positive

- **The wire contract becomes compile-time enforced**, at the cost of one constants class and
  zero infrastructure. This is the highest value-per-effort change available anywhere in these
  records, and unlike [ADR-0019](0019-avro-and-schema-registry.md) it is blocked by nothing.
- **One `AppConfig`.** Env-var override for [ADR-0021](0021-docker-compose-local-environment.md)
  is implemented once, correctly.
- **One build command** (`mvn clean install` at the root), which is what CI needs to exist at
  all.
- **A home for generated Avro classes**, unblocking [ADR-0019](0019-avro-and-schema-registry.md)
  structurally.
- **Shared plugin and encoding configuration**, with per-module `maven.compiler.release` making
  the JDK split explicit instead of incidental.
- **A place for a fourth module** ([ADR-0022](0022-read-api-over-cassandra.md)) that does not
  add a fourth disconnected project.
- **A home for tests**, which currently have nowhere natural to live.

### Negative

- **Every import in the consumer changes.** Moving models into `com.imdb.common.model` touches
  every file that references `Actor`, `News` or `AppConfig` — mechanical, but it is a
  whole-repository diff.
- **The JSON-library separation is awkward.** Removing `jsonAsString()` from the models to keep
  `imdb-common` dependency-free means serialisation moves to a per-module writer, so the models
  become dumber and each side gains a small serialiser. Cleaner design, more files, and the
  temptation to just add `org.json` to `imdb-common` will be constant — and yielding to it
  reintroduces the exact conflict ADR-0016 identified.
- **`imdb-common` becomes a coupling point.** A change to it forces both modules to rebuild and
  redeploy, which is precisely the independence ADR-0016 valued. Mitigated by keeping its
  surface tiny, not eliminated.
- **The three `.idea/` directories must be consolidated** into one project definition, and the
  committed IntelliJ files rewritten.
- **`mvn install` at the root builds everything**, so a Spark-module compile error blocks the
  producer's build — a real regression in independence.
- **Version management is now split by convention**: some versions in the parent, some in
  modules, with only a comment explaining why. A future contributor will try to "tidy" SLF4J
  into the parent and break the processor.
- **Effort with no user-visible outcome.** Pure restructuring; nothing works better afterwards
  except the things it unblocks.

### Neutral

- `groupId projet.stdt` and version `1.0-SNAPSHOT` are already shared, so the modules already
  look like a multi-module build ([ADR-0016](0016-standalone-maven-modules.md)).
- Either module can still be built alone from its own directory.
- Renaming the repository to `imdb-streaming-pipeline` aligns it with the parent `artifactId`.

## Alternatives considered

### Shared constants class only, copied into both modules

Extract `NewsFields` / `ActorFields` and **duplicate** the file. Gets compile-time safety within
each module with no restructuring at all. Rejected because duplicated constants can diverge in
exactly the way the constants exist to prevent — but it is a legitimate ten-minute stopgap if
the restructuring is deferred.

### A round-trip test only, no shared module

Put an integration test somewhere that asserts producer output parses under consumer field
reads. Catches the failure mode without touching the build. Rejected as insufficient — it needs
a home, which is the shared module — but it is the single most valuable *piece* of this proposal
and should not wait for the rest.

### Wait for [ADR-0019](0019-avro-and-schema-registry.md)

Avro codegen would solve the contract problem properly and make constants redundant. Rejected on
sequencing: ADR-0019 is blocked behind
[ADR-0018](0018-migrate-to-structured-streaming.md), which is a large rewrite. The data-loss
risk should not wait behind two big changes — and ADR-0019 needs this module anyway.

### Keep [ADR-0016](0016-standalone-maven-modules.md) and accept the duplication

Defensible while there are two modules and one developer. Rejected because the third module is
proposed, the contract bug is a real data-loss path, and three of the seven proposed decisions
are harder without this.

### Gradle multi-project

Handles divergent per-subproject dependency graphs more gracefully than Maven, with real
configuration isolation — genuinely better suited to this repository's specific problem.
Rejected on migration cost and familiarity; Maven with scoped `dependencyManagement` is
sufficient.

## Verification (once implemented)

- Root `pom.xml` with `packaging=pom` and four `<modules>`; each module declares `<parent>`.
- `imdb-common/pom.xml` has **no runtime dependencies** beyond `provided` scope.
- One `AppConfig`; no `util.AppConfig` / `config.AppConfig` pair.
- Both modules reference shared field-name constants; no JSON field-name string literals in
  the consumers.
- `mvn clean install` at the root builds all modules.
- **Acceptance test:** rename a constant in `imdb-common` and confirm the build fails in
  whichever module was not updated.

## Notes

Do this **first** among the proposed decisions. It is the cheapest, it removes a live data-loss
risk, it is blocked by nothing, and it is a prerequisite for
[ADR-0019](0019-avro-and-schema-registry.md) and a convenience for
[ADR-0018](0018-migrate-to-structured-streaming.md) and
[ADR-0022](0022-read-api-over-cassandra.md).