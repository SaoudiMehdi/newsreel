# ADR-0082: A service exits when one of its threads dies

- **Status:** Accepted
- **Date:** 2026-10-24
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0021](0021-docker-compose-local-environment.md) (Compose), [ADR-0045](0045-metrics-and-alerting.md) (metrics, the health check)

## Context

On 2026-10-24 at 01:09, Cassandra refused connections for a moment, probably as the host
woke from sleep, just as news-matcher and actor-consumer started. `CassandraConnector`
threw `AllNodesFailedException`, and the main thread of both services died. Neither
process exited: `MetricsServer`'s HTTP thread isn't a daemon, so the JVM kept running.
`/metrics` still answered, so the health check stayed green, and Docker's
`restart: unless-stopped` never fired. For 16 hours the producer kept publishing to
NewsTopic while nothing was stored, and the site showed day-old news. A manual
`docker restart` fixed it at once.

## Decision

- **A thread that dies of an uncaught exception exits the JVM with status 1.**
  `FailFast.install()` (newsreel-common) sets the default uncaught-exception handler; it
  prints the thread and the stack trace to stderr, then calls `Runtime.exit(1)` so the
  shutdown hooks still close the Kafka and Cassandra clients.
- **The long-running services call it first in `main`:** producer, news-matcher and
  actor-consumer. One-shot jobs (schema-init, index-sync, the dead-letter replayer) don't
  need it: they have no metrics server and already exit when they fail.
- **Docker does the retrying.** Their `restart: unless-stopped` policy starts the container
  again, and Cassandra or Kafka is usually back by then. No in-process reconnect loop.

## Consequences

- A startup failure, or a work thread dying later (the feed poller, the actor-index loader),
  now ends in a restart within seconds, instead of a silent stop. A restart loop is visible
  in `docker compose ps` and in Prometheus' `ServiceDown` and consumer-lag alerts.
- Threads owned by client libraries (Kafka, the Cassandra driver) handle their own
  exceptions, so this doesn't add restarts in normal operation. If one ever lets an
  exception escape, the service restarts: preferable to running half-dead.
- The health check still only asks `/metrics`. It doesn't need changing: a service whose
  work has stopped no longer outlives it.
