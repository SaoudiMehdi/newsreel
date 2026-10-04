# ADR-0043: A Spring Boot read API and page over the serving tables

- **Status:** Accepted
- **Date:** 2026-10-04
- **Deciders:** Mehdi SAOUDI
- **Implements, with changes:** [ADR-0022](0022-read-api-over-cassandra.md). ADR-0022 stays as written (Proposed) and is not edited; this ADR records what was built.
- **Related:** [ADR-0008](0008-cassandra-query-first-data-model.md), [ADR-0030](0030-datastax-driver-4-migration.md), [ADR-0036](0036-feedpoller-and-newsmatcher.md), [ADR-0039](0039-free-rule-based-role-classifier.md), [ADR-0040](0040-end-to-end-checks-in-github-actions.md), [ADR-0023](0023-observability-stack.md)

## Context

The pipeline produces correct, daily-fresh data: the actor index, today's birthdays,
matched news and each link's role, all checked end to end in CI. But nothing **shows** it.
The only way to read "who was born today, and what's the news about them" was `cqlsh`.

ADR-0022 proposed a Spring Boot read API for an earlier version of the system: movie
tables, `newsTable`, Spark, Java 17. Since then:
- the movie tables are gone (ADR-0037);
- `news_by_actor` exists (ADR-0036), with a role per link (ADR-0039);
- the restart gap is fixed;
- every module is on Java 21.

Two ways to build it were weighed:
- **The JDK's built-in HTTP server** (no framework, no new dependency). A version was
  written and tested.
- **Spring Boot**, as ADR-0022 proposed.

The owner chose **Spring Boot**. It's a standard, widely known framework; it gives health
and metrics (Actuator, which ADR-0023 will need), validation and error handling; it grows
easily if the API gains authentication or more endpoints; and it moves this module onto
the Cassandra driver 4.x, which ADR-0030 wants for the whole repository.

## Decision

**A new `read-api` module: a Spring Boot 4.1 application (Spring MVC on Tomcat, virtual
threads, Spring Data Cassandra's `CqlSession` on driver 4.19, Actuator) serving read-only
JSON and one HTML page.**

| Endpoint | Returns | Reads |
|---|---|---|
| `GET /` | The **Born Today** page: actors born on a day (today by default), most notable first, with their latest news, subjects first | via `/api/born-today` |
| `GET /api/born-today` `?date=MM-DD&inNews=true&limit=50&newsPerActor=3` | The same as JSON. `inNews=true` keeps only actors with news | 1 `actors_by_birthday` partition, plus one `news_by_actor` partition per actor, sent asynchronously together |
| `GET /api/actors/{id}` | One actor, typed: dates, age (at death if dead), sitelinks, Wikidata and TMDB ids | 1 point read |
| `GET /api/actors/{id}/news` `?role=&limit=&before=` | An actor's news, newest first, with role; `next` is the `before` value for the next page | 1 partition read (keyset paging on `publishedAt`, not driver paging state) |
| `GET /api/news/{id}` | One article | 1 point read |
| `GET /health` | Actuator health, including Cassandra: `200` UP, `503` DOWN | the driver's health check |

How it's built:

- **Its own Spring Boot parent.** `read-api` inherits from `spring-boot-starter-parent`
  4.1.1, not the repository's root POM. The root pins Jackson 2.18, Logback and JUnit 4 for
  the pipeline modules, which would override the versions Spring Boot is built and tested
  with. It stays in the root reactor, so `mvn clean install` builds everything. Spring
  Boot's BOM manages its versions, including Jackson 3, driver 4.19 and JUnit 6.
- **Ports and adapters, in three packages:**
  - **`domain/`** is plain Java with no Spring or Cassandra import:
    - typed models (`Actor` with the age rule, `NewsLink`, `Role`, ...);
    - the `ActorReadStore` port;
    - the services that hold the rules: `BornTodayService` (assembly, subjects first)
      and `ActorService` (role filter, paging).
  - **`infrastructure/`** holds the Cassandra adapter and the Spring wiring
    (`DomainConfig`).
  - **`web/`** is HTTP only. It validates and parses parameters into typed values, calls a
    service, maps the result to response records (`dto/Responses`), and turns errors into
    JSON.
  - The rules are tested as plain unit tests, and swapping the store touches one package.
- **Partition reads only.** The port has one read per method. The adapter implements each
  as one prepared single-partition or point read, over the `CqlSession` that Spring Boot
  configures from `spring.cassandra.*` (keyspace, local datacenter, `LOCAL_ONE`). The API
  can't express a scan.
- **Explicit CQL, not JPA or Spring Data repositories.** JPA is for relational databases
  and doesn't apply to Cassandra. Spring Data Cassandra's repositories would hide the
  `LIMIT`, the `publishedAt < ?` bound and the parallel per-actor reads, and make an
  accidental scan easy to write. One adapter class with prepared statements keeps the
  "one partition per read" rule visible.
- **Typed once, at the edge.** Text columns (ADR-0008) become dates, integers, instants and
  roles in the adapter (`TextValues`); the domain only sees typed values. A value that
  doesn't parse becomes `null`, never an error. Responses are Java records serialized by
  Jackson.
- **"Subjects first" is done in memory.** `role` isn't part of the clustering key. The API
  reads 4× the links it shows, then orders subjects before mentions, newest first within
  each.
- **Read-only.** Only `GET` mappings; anything else gets a JSON `405`.
- **Errors are JSON with a status** (`@RestControllerAdvice`): 400 for bad input (the date,
  ids and numbers are validated), 404 for something missing or an unknown path, 405, and
  500 (logged).
- **Feed text is untrusted.** The page inserts every feed string with `textContent`, never
  as HTML; links must be `http(s)` and open with `noopener noreferrer`. Every response
  carries `nosniff`, and API answers carry `no-store`.
- **Not exposed.** There's no authentication, rate limiting or CORS. The server binds
  `127.0.0.1` by default; the container binds `0.0.0.0`, and Compose publishes it on the
  host's **127.0.0.1:8080 only**. Exposing it beyond the machine needs a decision of its
  own, and Spring Security would be the natural next step.
- **Packaged like the other images:** a thin jar plus its dependencies in `lib/`, run as
  `java -cp app/*:lib/* readapi.ReadApiApplication`.

## Consequences

### Positive

- **The pipeline has a visible output:** open `http://localhost:8080/`, or
  `curl /api/born-today`.
- **Standard and extensible.** Actuator gives `/health` with a Cassandra check now, and
  Prometheus metrics later (ADR-0023) with configuration. Security, validation and OpenAPI
  are a starter away.
- **A first module on driver 4.x** (ADR-0030), proving the migration path; the consumers
  stay on 3.x for now.
- **Testable at every layer without Cassandra.** The domain services are plain JUnit tests
  on an in-memory `ActorReadStore`. `@WebMvcTest` covers only HTTP concerns. A `DevServer`
  (test scope) runs the real application with Cassandra auto-configuration excluded and
  sample data, to preview the page without Docker.
- **Verified end to end:** stage 8 of the CI check calls `/health`, `/api/born-today`, an
  actor's news and the page on the running stack, and checks a 404.

### Negative

- **Heavier than the JDK-server version:** about 85 dependency jars, a few seconds to
  start, and more memory, though it fits the images' default 256 MB heap. Acceptable for
  one service; it's the price of the framework.
- **Two Cassandra drivers in the repository** (3.x in `stream-processor`, 4.x here) until
  ADR-0030 migrates the consumers.
- **A separate version line.** Spring Boot upgrades are their own task, and Dependabot
  sees two dependency trees.
- **`born-today?inNews=true` reads one partition per actor born that day** (~200 on a
  typical day, capped at 1,000). They're asynchronous and fast, but it's N+1 by design. A
  per-day cache (Spring's `@Cacheable`) is the fix if it ever matters.
- **Keyset paging on `publishedAt` can skip** an article that shares the exact timestamp
  of a page boundary. That's rare (second precision, per actor) and accepted.

### Neutral

- If Cassandra is unreachable at start-up, the application exits and Compose restarts it
  (`restart: unless-stopped`). In Compose it starts after `schema-init`, so Cassandra is up.
- Metrics (ADR-0023), name search (which needs a new table) and movies (no data) are out
  of scope.

## Verification

- 23 tests, today fixed at 2026-10-04 (UTC):
  - `BornTodayServiceTest` (7, plain JUnit): today in UTC and age at death; subjects first,
    then newest; `inNews` and the count before filtering; the limit capping both actors
    and reads; no news reads when none are wanted; the age rules; an empty day.
  - `ActorServiceTest` (4, plain JUnit): profile age; the role filter's window; pages that
    follow each other without gaps; article lookup.
  - `TextValuesTest` (4): dates, integers, instants round-tripping the stored form, roles
    (null for rows written before ADR-0039).
  - `ApiControllerTest` (8, `@WebMvcTest`): typed JSON; parameters reaching the services;
    the paging cursor; JSON 400 (including an impossible day such as 02-30), 404 (including
    unknown paths) and 405; response headers; the page served and free of `.innerHTML`.
- A mechanical check: `domain/` imports nothing from Spring, the driver or `web/`, and
  `web/` imports nothing from `infrastructure/`.
- `DevServer` exercised with `curl`: every endpoint, error code and header, with `/health` UP.
- The image's layout reproduced locally: thin jar plus `lib/`; the app starts Spring and
  Tomcat and reaches the Cassandra connection.
- End-to-end stage 8, checked locally against the dev server.
