# ADR-0059: Serve the dead letters on an operator port, never on the public one

- **Status:** Accepted
- **Date:** 2026-10-09
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0044](0044-dead-letter-topic.md) (the dead letters page; amends it), [ADR-0043](0043-read-api-and-page.md) (the read API)

## Context

ADR-0044 put the dead letters page (`/dead-letters.html`) and its API (`/api/dead-letters`)
on the read API's only port, 8080, the same port that serves the website. The security
review rated this the main finding against running the service on a server:

- **The page shows what should stay internal:** raw pipeline payloads, exception messages
  and stack traces, with class names. Anyone who can reach the website can read them.
- **It's expensive:** each request opens its own Kafka consumer and reads up to 200
  records. A burst of requests (on virtual threads, so nothing limits them) opens as many
  broker connections, and can exhaust the broker or the 256 MB heap.

`SECURITY.md` called the page "not meant to be published", but nothing enforced it. The
README asked a future reverse proxy to block the paths, which is one forgotten rule away
from publishing them.

The management port (8081, Actuator) can't host the page. Spring runs it as a separate
context that serves only Actuator endpoints.

## Decision

- **A second Tomcat connector, the operator port, 8082** (`ops.port`). Like 8080 it binds
  `127.0.0.1` unless told otherwise (`ops.address`). The container sets `0.0.0.0`, and
  Compose publishes it on the host's `127.0.0.1` only. On a server, a reverse proxy would
  forward 8080 and nothing else, and operators would reach 8082 over an SSH tunnel.
- **On any other port, operator paths answer 404**, with the same body as an unknown
  path, so nothing tells the public they exist. The operator port serves everything, so
  the page can use the site's assets.
- **The check uses the routed path, not the raw URI.** It reads the path after Tomcat has
  decoded it, removed `;parameters` and resolved `.` and `//`, and ignores case. A first
  version compared the raw URI. On a live server, `/api/dead%2dletters`,
  `/%61pi/dead-letters`, `/api;x=y/dead-letters`, `/%64ead-letters.html`,
  `/./dead-letters.html` and `//dead-letters.html` all got through to the handlers. With
  the routed path, all 21 variants tried answer 404.
- **At most 2 dead-letter reads run at once.** A further request gets a 503 with
  `Retry-After: 5`, instead of opening another consumer.
- **The public home page no longer links to the dead letters**, and no longer fetches
  their count.

## Consequences

### Positive

- The dead letters can't be reached from the public port, however the path is written.
  Exposing the service no longer depends on a proxy rule.
- A burst of requests costs at most two Kafka consumers.

### Negative

- **One more port to know.** Operators open `http://localhost:8082/dead-letters.html`;
  bookmarks to `:8080/dead-letters.html` now get a 404.
- **The home page no longer shows the dead-letter count.** The `DeadLetterRecorded`
  alert remains the way to notice one (ADR-0045).

### Neutral

- If more operator pages appear, they go on the same port: add their paths to
  `OperatorPort.isOperatorPath`.

## Alternatives considered

- **Leave it to the reverse proxy**: one forgotten rule publishes it, as the review noted.
- **Authentication on the page**: it adds credentials to manage and a login to the site,
  which has no accounts by design (the privacy page promises none).
- **Serve it from the management port**: not possible without moving it into an Actuator
  endpoint, which serves JSON, not a page and its assets.
- **Remove the page** and keep only `DeadLetterReplayer --dry-run`: it would work, but the
  page is the quickest way to see why a record failed.

## Verification

- **`DeadLetterControllerTest`:**
  - on the operator port, the API, the page and its assets as before;
  - on the public port, a 404 for each, with nothing read from Kafka;
  - the home page has no link;
  - "busy" is a 503 with `Retry-After`.
- **`OperatorPortTest`:** the paths, their case, and the routed path used instead of the
  raw URI.
- **`KafkaDeadLetterReaderTest`:** with two reads in flight a third is refused, and each
  read gives its slot back.
- **The dev server, on a real Tomcat:** 8080 answers 404 for all 21 spellings tried, while
  8082 serves the page and the API, and the site works on both. All three ports listen
  on `127.0.0.1`.
- **End to end (stage 9):** the poison record is read from 8082, and 8080 answers 404 for
  the page, the API and five encoded spellings.
