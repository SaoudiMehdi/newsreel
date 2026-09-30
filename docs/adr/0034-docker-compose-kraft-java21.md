# ADR-0034: Implement ADR-0021 with KRaft Kafka and Java 21 images

- **Status:** Accepted
- **Date:** 2026-09-30
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0021](0021-docker-compose-local-environment.md) (amended by this record), [ADR-0013](0013-env-vars-for-secrets.md), [ADR-0012](0012-csv-local-cache-tier.md), [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md), [ADR-0029](0029-java-21-and-dependency-refresh.md)

## Context

[ADR-0021](0021-docker-compose-local-environment.md) proposed a Docker Compose stack for
local development. It was written for the Spark-era system:

- ZooKeeper plus `confluentinc/cp-kafka:7.6.1`.
- `eclipse-temurin:8-jre` for the processor, because Spark 1.6 needed JDK 8, and
  `17-jre` for the producer.
- Services named after `ActorStreamConsumer` / `NewsStreamConsumer`.
- CPU limits to stop two Spark `local[*]` containers oversubscribing the host.

Since then, [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md) removed Spark,
[ADR-0029](0029-java-21-and-dependency-refresh.md) moved both modules to Java 21 and
`kafka-clients` 4.x, and the build became one Maven reactor with a shared `imdb-common`
([ADR-0031](0031-shared-module-owns-wire-codec.md)). ADR-0021's intent holds: one command,
start-up order enforced by the machine, secrets from the environment. Several of its
specifics don't.

## Decision

**Implement ADR-0021 with a KRaft-mode Kafka, Java 21 images built from one multi-stage
Dockerfile, and an environment override in `AppConfig`.**

**Services** (`docker-compose.yml`):

| Service | Image | Role |
|---|---|---|
| `kafka` | `apache/kafka:4.0.2` | Single-node KRaft (broker + controller, **no ZooKeeper**). Listeners: `kafka:19092` inside the network, `localhost:9092` on the host. Auto topic creation off. |
| `kafka-init` | same | One-shot: creates `ActorTopic` and `NewsTopic` with **3 partitions** (`--if-not-exists`) |
| `cassandra` | `cassandra:4.1` | `MAX_HEAP_SIZE=512M`; health check with `cqlsh` |
| `schema-init` | `stream-processor` target | One-shot `cassandra.SchemaInitializer` (keyspace, tables, CSV seed) |
| `actor-consumer`, `news-consumer` | `stream-processor` target | `ActorConsumer`, `NewsConsumer` |
| `kafka-producer` | `kafka-producer` target | `ProducerApplication`, **only with `--profile producer`** |

- **Start-up order:** `depends_on` with `service_healthy` for Kafka and Cassandra, and
  `service_completed_successfully` for the two one-shot jobs.
- **Images:** one root `Dockerfile`. A `maven:3.9-eclipse-temurin-21` stage builds the whole
  reactor once, then two `eclipse-temurin:21-jre` targets hold each module's jar plus its
  runtime dependencies on the classpath. No fat jar and no shade plugin. They run as a
  non-root user, with `-Xmx256m` by default.
- **Working directory:** each image copies its module's `src/main/resources` into `/app`,
  because the CSV and stopword paths in `config.properties` are relative to the module
  directory. That keeps one set of paths valid on the host and in the container.
- **Configuration:** `AppConfig` now checks an environment variable before
  `config.properties`. The variable name is the key upper-cased with dots replaced by
  underscores (`kafka.broker` → `KAFKA_BROKER`), and a blank variable counts as unset. The
  lookup lives in `EnvOverride`, which is unit-tested. Compose sets only `KAFKA_BROKER` and
  `CASSANDRA_HOST`.
- **Secrets:** `IMDB_API_KEYS` is passed from the host shell or a git-ignored `.env` into
  the producer only. It is never in an image.
- **Volumes:** named volumes for Kafka and Cassandra data. The producer's actor cache
  directory is bind-mounted, so runtime appends stay on the host
  ([ADR-0012](0012-csv-local-cache-tier.md)).

## Consequences

### Positive

- **No ZooKeeper, and one fewer container.** Kafka 4 doesn't support ZooKeeper at all, so
  KRaft isn't the "less-travelled" option ADR-0021 described; it's the only one.
- **One JDK everywhere (21)**, and one Dockerfile, instead of two base images.
- **Topics start with 3 partitions**, so running more consumer instances has an effect
  immediately (architecture §9).
- **Any config key can be overridden per environment**, not just in Compose. This is the
  first real implementation of ADR-0013's "environment over properties".
- **`docker compose up` needs no API key.** The producer is opt-in, so the default stack
  is Kafka, Cassandra with seeded data, and two idle consumers.

### Negative

- **Not verified end-to-end.** The files pass `docker compose config` and the images build.
  But bringing the full stack up on the development laptop (about 4 GB for Docker) took the
  Docker engine down, so no record has yet been confirmed to flow through it. That needs a
  machine or CI runner with more memory.
- **Memory:** the stack still wants roughly 2.5–3 GB (Kafka 512 MB heap, Cassandra 512 MB
  heap, and two or three 256 MB JVMs, plus overhead). On smaller machines, run Kafka and
  Cassandra elsewhere and point `KAFKA_BROKER` / `CASSANDRA_HOST` at them.
- **The image build skips tests** (`-DskipTests`). Tests run in `mvn clean install` on the
  host and should run in CI. Building an image isn't a test gate.
- **An environment variable can now silently override a property.** A stray `KAFKA_BROKER`
  in a shell changes where a host-run process connects. The naming rule is predictable, but
  it's one more place a value can come from.

### Neutral

- ADR-0021's CPU-limit concern (two Spark `local[*]` containers) no longer applies.
- Named volumes persist topics and data across `up` / `down`. Use `docker compose down -v`
  for a clean slate. Restarts are safe either way: consumers resume from committed offsets
  (architecture §7.2).
- The README's manual setup stays as the no-Docker path.

## Alternatives considered

### Implement ADR-0021 exactly as written

Not possible: the Confluent 7.6 images run Kafka 3.6 with ZooKeeper, and a JDK 8 image can't
run code compiled for Java 21.

### A fat jar per module (maven-shade-plugin)

Gives a single file and `java -jar`. Rejected because it adds a build plugin, and merging
resource files (both `config.properties` and `logback.xml` sit at the classpath root) needs
care. Copying the jar and its dependencies onto the classpath gives the same result with
no build change.

### A property file per environment instead of environment variables

Rejected: it's another file to keep in sync, and it doesn't give containers or CI a way to
set a single value.

## Verification

- `docker compose config` validates the file (no engine needed).
- `docker compose build` produces `imdb-streaming-pipeline/stream-processor:dev` and
  `imdb-streaming-pipeline/kafka-producer:dev`.
- `EnvOverrideTest` covers the naming rule and the precedence: environment, then
  properties, then default.
- **Not yet done:** `docker compose up -d` on a machine with enough memory, then check that
  `kafka-init` and `schema-init` exit 0, and that `SELECT count(*) FROM
  imdb_keyspace2.actors` returns the seeded rows.

## Notes

This record amends ADR-0021 without editing it; ADR files in this repository are never
modified after the fact.
