# ADR-0013: Secrets in environment variables, config in properties files

- **Status:** Accepted
- **Date:** 2026-09-27 (retrospective — decision made during initial development)
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0011](0011-api-key-pool-rotation.md), [ADR-0016](0016-standalone-maven-modules.md), [ADR-0021](0021-docker-compose-local-environment.md)

## Context

The system has two kinds of external configuration with very different risk profiles.

**Non-secret settings** — broker address, topic names, Cassandra host and port, batch
interval, CSV paths, retry counts. Wrong values cause a visible startup failure. They are
environment-specific but harmless if disclosed, and they benefit from being visible and
reviewable in the repository.

**Secrets** — RapidAPI keys. A leaked key is immediately usable by anyone, and because
quota is per key ([ADR-0011](0011-api-key-pool-rotation.md)), a leak is directly
monetisable at the owner's expense. More to the point: this is a **public repository**. A
key committed once is compromised permanently, since rewriting git history does not
un-publish what has already been cloned, forked or scraped.

Mixing the two in one file is how keys end up in git. Someone adds `api.key=abc123` next to
`api.host=…` because that is where API settings live, and the commit looks unremarkable in
review.

## Decision

**Split the two by mechanism**, so that a secret in the wrong place is structurally
impossible rather than merely discouraged.

**Secrets: environment variables only.**

```java
// api/ImdbApiClient.loadApiKeys()
String raw = System.getenv("IMDB_API_KEYS");   // comma-separated pool
if (raw != null && !raw.isEmpty()) return raw.split(",");
String single = System.getenv("IMDB_API_KEY"); // single-key fallback
if (single != null && !single.isEmpty()) return new String[]{single};
log.warn("No API keys found. Set IMDB_API_KEYS (comma-separated) or IMDB_API_KEY env var.");
return new String[0];
```

There is no properties key for an API key and no code path that reads one. Missing keys
produce a warning and an empty pool rather than a crash.

**Non-secrets: `config.properties` on the classpath**, one per module, loaded by a
fail-fast `AppConfig`:

```java
static {
    try (InputStream in = AppConfig.class.getClassLoader()
                              .getResourceAsStream("config.properties")) {
        if (in == null) throw new ExceptionInInitializerError("config.properties not found on classpath");
        props.load(in);
    } catch (IOException e) { throw new ExceptionInInitializerError(...); }
}
```

Accessors are `get(key)`, `get(key, default)`, `getInt(key, default)`, with defaults
supplied at every call site. `config.properties` carries a comment pointing at the env vars
for keys.

## Consequences

### Positive

- **A key cannot be committed by following the existing pattern**, because there is no
  pattern to follow — no properties key exists for it. The separation is structural.
- **Non-secret config is reviewable in the repository**, so a broker address change shows up
  in a diff.
- **Fail-fast on missing config** — an absent `config.properties` throws during class
  initialisation, not on first use in a Spark batch twenty seconds later.
- **Defaults at every call site** mean the application starts with a sensible local
  configuration even from a sparse properties file.
- **Env vars are container-native**, so [ADR-0021](0021-docker-compose-local-environment.md)
  needs no change to the secrets mechanism.
- The multi-key format (`IMDB_API_KEYS` comma-separated) keeps the pool out of the file too.

### Negative

- **Missing keys are a warning, not an error.** With an empty pool, `getResponseApi` runs its
  full retry loop against every request with an empty `x-rapidapi-key` header, logs three
  errors, and returns `null`. The application appears to run and produces nothing. Failing
  fast when a key is required would be better.
- **Env vars are visible to anything that can read the process environment** — `/proc/PID/environ`,
  a crash dump, a shell history containing the `export`. Adequate for a local portfolio
  project, not for production; a secrets manager is the production answer.
- **No environment overlays.** One `config.properties` per module with no
  `-Dspring.profiles`-style dev/staging/prod selection, and no ability to override a
  properties value from the environment. Changing the broker address for another environment
  means editing a file inside the JAR or rebuilding.
- **Two `AppConfig` classes** — `util.AppConfig` and `config.AppConfig` — identical in
  behaviour, in different packages, in different modules
  ([ADR-0016](0016-standalone-maven-modules.md)). A fix to one does not reach the other.
- **Defaults are duplicated in code and in the properties file.** Both declare
  `localhost:9092`, `ActorTopic`, `20000`. They can disagree, and the file wins silently —
  which is exactly how the shared-checkpoint-directory bug arises: both consumers declare
  *different* in-code defaults for `spark.checkpoint.dir`, and the single properties key
  overrides both. See [architecture §12](../architecture.md#12-known-limitations).
- **`getInt` throws `NumberFormatException`** on a malformed value rather than falling back
  to the default, and that happens inside static initialisation.

### Neutral

- `cassandra.keyspace` is declared in `config.properties` and never read — the keyspace is
  hardcoded in every CQL string ([ADR-0008](0008-cassandra-query-first-data-model.md)).
- CSV paths are configurable but resolved relative to the working directory, not the
  classpath ([ADR-0012](0012-csv-local-cache-tier.md)).

## Alternatives considered

### A `.env` file, git-ignored

Convenient for local development and a common pattern. Rejected on the failure mode: it
relies on `.gitignore` being correct, and a single `git add -f` or a fresh clone with a
slightly different ignore file leaks the key. "Structurally impossible" beats "conventionally
avoided" for a public repo.

### A secrets manager (Vault, AWS Secrets Manager)

The production answer, and where this goes if the project is ever deployed. Rejected as
disproportionate for a locally-run project — it would add a service dependency to `mvn
exec:java`.

### Encrypted properties (Jasypt or similar)

Keeps everything in one file with the secret encrypted. Rejected because it relocates the
problem to the decryption password, which then needs the same treatment.

### JVM system properties (`-Dapi.key=…`)

Works, and allows per-run override. Rejected for secrets specifically: system properties
appear in the process command line, visible to every user via `ps`. Strictly worse than env
vars.

### Spring Boot `@ConfigurationProperties` with profiles

Would solve the overlay and typed-binding gaps properly. Rejected — neither module uses
Spring, and adopting it for configuration alone is disproportionate. Becomes available with
[ADR-0022](0022-read-api-over-cassandra.md).

## Verification

- `api/ImdbApiClient.loadApiKeys()` reads `IMDB_API_KEYS` / `IMDB_API_KEY`; no properties key
  for credentials exists.
- `util/AppConfig.java` and `config/AppConfig.java` — fail-fast static initialiser.
- Neither `config.properties` contains a credential; the producer's carries the env-var
  comment.
- `grep -r "rapidapi-key"` finds only header names, never a value.

## Notes

**Applied 2026-09-28:** `AppConfig.getInt` (both copies) no longer throws
`NumberFormatException` on a malformed value — falls back to the default instead.

Remaining, no ADR needed: an empty key pool is still a warning rather than a startup
failure in the producer — skipped deliberately, since `ImdbApiClient` is retired outright
by [ADR-0027](0027-tmdb-as-sole-data-provider.md); let `AppConfig` fall back to
`System.getenv` for any key so non-secrets can be overridden per environment (relevant
once [ADR-0021](0021-docker-compose-local-environment.md) lands). The
checkpoint-directory item is moot — [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md)
removed checkpoint directories entirely.