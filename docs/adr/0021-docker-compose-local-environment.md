# ADR-0021: Containerise the stack with Docker Compose

- **Status:** Proposed — **not implemented**
- **Date:** 2026-09-27
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0013](0013-env-vars-for-secrets.md), [ADR-0017](0017-one-spark-application-per-topic.md), [ADR-0023](0023-observability-stack.md)

## Context

Running this system currently requires, per the README, a locally installed ZooKeeper, Kafka
broker, and Cassandra, plus manual topic creation, a schema-initialisation run, two Maven
builds, and three long-lived processes in three terminals — in a specific order, with a JDK 8
on `PATH` because Spark 1.6 will not run on anything newer
([ADR-0006](0006-spark-streaming-dstream-api.md)).

For a portfolio project that ordering is the problem. A reviewer who wants to see the pipeline
work has to install three pieces of infrastructure and get a JDK 8 onto a machine that probably
has 17 or 21. Most will read the README and stop. The system's most interesting property — that
it actually runs end to end — is the one thing hardest to observe.

It also makes the local setup unverifiable. The README's start-up sequence has never been
tested by anything; nothing catches it drifting from reality, and the current instructions
already omit that `SchemaInitializer` must run *before* the consumers and that `actors.max`
actors will not appear without an API key.

There is a further wrinkle: paths. CSV files are resolved **relative to the working directory**
rather than the classpath ([ADR-0012](0012-csv-local-cache-tier.md)), so the applications only
work when launched from inside their module directory. Containerising forces that to be fixed
or made explicit, which is a benefit disguised as an obstacle.

## Decision

Provide a `docker-compose.yml` bringing up the whole stack, plus a Dockerfile per module.

**Services**

| Service | Image | Notes |
|---|---|---|
| `zookeeper` | `confluentinc/cp-zookeeper:7.6.1` | Required by the Kafka image |
| `kafka` | `confluentinc/cp-kafka:7.6.1` | Healthcheck on broker API versions |
| `kafka-init` | same | One-shot: creates `ActorTopic`, `NewsTopic`; `restart: "no"` |
| `cassandra` | `cassandra:4.1` | Healthcheck `cqlsh -e "describe keyspaces"` |
| `schema-init` | built from `stream-processor` | One-shot `cassandra.SchemaInitializer` |
| `kafka-producer` | built from `kafka-producer` | Depends on `kafka` healthy |
| `actor-consumer` | built from `stream-processor` | `ActorStreamConsumer` |
| `news-consumer` | built from `stream-processor` | `NewsStreamConsumer` |

**Dependency ordering** via `depends_on` with `condition: service_healthy` for the
infrastructure and `service_completed_successfully` for the one-shot jobs — which is what
encodes the README's implicit ordering as something the machine enforces.

**Base images:** `eclipse-temurin:8-jre` for `stream-processor` (Spark 1.6 requires JDK 8) and
`eclipse-temurin:17-jre` for `kafka-producer`, which has no such constraint. The split is
visible in the Dockerfiles, which is better documentation of the constraint than prose.

**Configuration** — `config.properties` values overridden by environment, requiring `AppConfig`
to consult `System.getenv` before `props` ([ADR-0013](0013-env-vars-for-secrets.md)):

```yaml
environment:
  KAFKA_BROKER: kafka:9092
  CASSANDRA_HOST: cassandra
  IMDB_API_KEYS: ${IMDB_API_KEYS:-}    # from the host, never baked into an image
```

**Secrets** stay environment-injected from the host shell or a git-ignored `.env`; no key is
ever copied into an image layer.

**Volumes:** named volumes for Cassandra data and Kafka logs; the CSV cache
([ADR-0012](0012-csv-local-cache-tier.md)) bind-mounted so writes from `addActorToFile()`
persist to the host and remain reviewable.

Target: `docker compose up` produces a populated Cassandra with no API key, and a live pipeline
with one.

## Consequences

### Positive

- **`docker compose up` replaces a page of instructions.** For a portfolio project this is the
  difference between a reviewer seeing the system run and reading about it.
- **No JDK 8 on the host.** The Spark 1.6 constraint is confined to one container, which is the
  only thing that makes the version pin tolerable for a contributor.
- **Start-up ordering becomes executable.** `depends_on` + healthchecks encode what the README
  currently states in prose and nothing verifies.
- **Reproducible versions.** Pinned images remove "works on my Cassandra 3.11".
- **Forces the working-directory/classpath path problem to be fixed**, or at least made
  explicit and configured.
- **Enables CI.** A smoke test can bring up the stack, produce a record and assert it lands in
  Cassandra — the first automated end-to-end verification the project would have.
- **Clean foundation for [ADR-0023](0023-observability-stack.md)**: Prometheus, Grafana and the
  exporters are additional services in the same file.
- Containerising the producer with JDK 17 while the processor stays on 8 makes the asymmetry
  legible rather than surprising.

### Negative

- **Docker becomes a prerequisite**, which is a smaller ask than three services plus a JDK 8,
  but not zero — and it excludes anyone who wants to run pieces natively in an IDE.
- **A second definition of how the system is configured and started**, alongside the README
  and the properties files. Three sources, and they will drift. The README should be reduced
  to pointing at Compose.
- **`AppConfig` must change.** Environment override is a prerequisite, so this is not a
  documentation-only change ([ADR-0013](0013-env-vars-for-secrets.md)).
- **Spark `local[*]` inside a container sees the host's cores** unless constrained, so two
  consumer containers each claim all of them and oversubscribe — the problem from
  [ADR-0017](0017-one-spark-application-per-topic.md), now with container limits needed to
  contain it.
- **Cassandra and Kafka are memory-hungry.** The full stack wants ~4 GB; on a modest laptop
  Cassandra's default heap alone will struggle, so `MAX_HEAP_SIZE` must be tuned down.
- **Two Dockerfiles with two base images** to maintain, and a fat-JAR build step neither module
  currently has (`maven-shade-plugin` is not configured).
- **First-run offset semantics matter.** With named volumes, topics and data persist across
  `up`/`down`, so a `docker compose down -v` is needed for a truly clean run — and that
  interacts with the restart gap ([ADR-0007](0007-kafka-direct-stream.md)): a stale consumer
  resumes at the tail and appears to do nothing.
- **This is dev tooling, not deployment.** Compose is not a production orchestrator, and
  presenting it as one would be misleading.

### Neutral

- ZooKeeper is needed only because the chosen Kafka image version still expects it; KRaft mode
  would remove it, at the cost of a less-travelled configuration.
- Cassandra 4.1 in the container versus the documented 3.x — CQL used here is compatible, but
  it is a version change worth stating.
- `kafka-init` and `schema-init` as one-shot services make idempotent setup explicit, which
  works because both are already idempotent
  ([ADR-0008](0008-cassandra-query-first-data-model.md)).

## Alternatives considered

### Scripted setup (`make up`, shell scripts)

Automates the README against locally installed services. Rejected: it still requires the host
to have Kafka, Cassandra and a JDK 8, which is the actual barrier.

### Kubernetes manifests / Helm chart

Production-shaped and would demonstrate more. Rejected as disproportionate for local
development, and it requires a cluster before anything can be seen at all — the opposite of
the goal.

### Testcontainers for integration tests only

Spins up Kafka and Cassandra per test run. Solves *verification* without solving *running*.
Genuinely valuable and complementary — the right way to test — but it does not help a reviewer
see the system work, and there are no tests to attach it to yet.

### Document more thoroughly and change nothing

Rejected: the instructions are already fairly complete and still unverified. Prose cannot
enforce ordering, and it cannot supply a JDK 8.

## Verification (once implemented)

- `docker-compose.yml` at the repository root; `Dockerfile` in each module.
- `AppConfig` consults `System.getenv` before `props`.
- `depends_on` uses `service_healthy` / `service_completed_successfully`.
- No API key in any Dockerfile or committed Compose file.
- **Acceptance test:** on a machine with Docker and no JDK, no Kafka and no Cassandra,
  `docker compose up` yields a populated `imdb_keyspace2` — verified by a scripted `cqlsh`
  count, not by eye.