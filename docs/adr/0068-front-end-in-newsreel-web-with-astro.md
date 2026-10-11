# ADR-0068: The front end moves to newsreel-web, built with Astro, behind one origin

- **Status:** Accepted
- **Date:** 2026-10-11
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:**
  - [ADR-0043](0043-read-api-and-page.md): the read API and its page;
  - [ADR-0050](0050-actor-search-and-ui-release-1.md): plain HTML, CSS and JavaScript with no
    build step, served by the read API;
  - [ADR-0059](0059-operator-port-for-dead-letters.md): the operator port;
  - [ADR-0065](0065-actor-photos-from-commons.md) and
    [ADR-0067](0067-read-api-hardening-for-the-front-end.md): photos, hardening.

## Context

The site's pages are plain HTML, CSS and JavaScript in `read-api/src/main/resources/static/`,
with no build step, served by the read API (ADR-0050). That was right for a handful of
pages. The front-end review (2026-10-11) set a much richer target:
- a design system, server-rendered pages with per-page titles and preview images;
- photos with credits, a trending chart with sparklines, search as you type.

Hand-written pages without components or a build step don't scale to that. The owner also
wants to work on the front end on its own, in VS Code.

The backend gaps the review listed are closed: descriptions (ADR-0060), standfirsts
(ADR-0061), trending movement and related actors (ADR-0063), photos (ADR-0065), and
hardening with photo flags in lists (ADR-0067). The front-end review found the API covers
every planned page.

That leaves one open question: **how the browser reaches the API.** Pages can fetch on the
server, but some things load in the browser:
- photos (`<img src>`);
- search as you type;
- absolute `og:image` URLs, which must work from the public site.

Meanwhile the read API listens on loopback only and "isn't meant to be exposed as is": it has
no authentication and no rate limits (ADR-0043).

## Decision

- **The front end lives in its own private repository, `newsreel-web`.** This repository
  stays the backend: pipeline, Cassandra and the read API. `newsreel-web/docs/api.md` is the
  client's contract, updated whenever the API changes.
- **Astro, rendered on the server** (Node). Pages are HTML from the server, with JavaScript
  only where something is interactive (search as you type, "load more"). It has a build
  step, unlike ADR-0050.
- **Server-side fetches go to `API_URL`,** an environment variable: `http://localhost:8080`
  locally, `http://read-api:8080` on the Compose network.
- **One origin for the browser:**
  - **In production, one reverse proxy serves the site.** It sends `GET /api/*` and the
    `/health` check to the read API, and everything else to Astro.
  - The proxy owns HTTPS, compression and **rate limits per client** (tighter on
    `/api/search` and `/api/actors/*/photo`).
  - **It never forwards the operator port (8082)** or anything but `GET`/`HEAD` to the API.
  - **In development, Astro's dev server proxies `/api` to `API_URL`.**

  So browsers need no CORS, photo URLs (`/api/actors/{id}/photo`) work unchanged, and the
  read API is still never exposed directly.
- **The read API's own pages stay until Astro reaches parity,** then a later ADR removes them.
  Until then they keep working, on the read API's port.
- **The principles carry over:**
  - no trackers, cookies or third-party requests;
  - a strict Content-Security-Policy, set by Astro, with no inline scripts;
  - text from feeds, Wikidata and Commons rendered as text;
  - accessibility.

## Consequences

### Positive

- Components, a build step and server rendering for the richer design.
- Per-page metadata, with `og:image` pointing at Newsreel's own photo URLs.
- Front-end work happens on its own, in its own repository, without touching the backend.
- **The browser's single origin keeps the security model simple:**
  - no CORS configuration on the API;
  - the photo privacy promise holds (ADR-0065);
  - one place for HTTPS and rate limits.

### Negative

- **A second runtime (Node) and one more service to deploy:** Astro, plus the proxy.
- **Two repositories to keep in step.** An API change needs `docs/api.md` updated, and
  `newsreel-web` adapted.
- **The proxy becomes the API's only protection** once exposed. Its rate limits and method
  and port rules are required, not optional.
- **Two front ends exist for a while:** the old pages and Astro.

### Neutral

- Nothing is hosted yet. The proxy (e.g. Caddy or nginx) and where it runs are chosen with
  the host, in a deployment ADR. This ADR only fixes the routing rules above.

## Alternatives considered

- **Astro endpoints that pass `/api/actors/*/photo` and `/api/search` through to the read
  API:**
  - it works without a proxy, but every photo then flows through Node;
  - its caching headers must be copied by hand;
  - HTTPS and rate limits still need a proxy in front anyway.
- **Expose the read API on its own origin, with CORS:** a second public origin to secure,
  and absolute API URLs in the pages.
- **Keep the plain pages in the read API:** no build step, but no components, no server
  rendering per page, and front-end work stays in the backend repository.
- **A single-page app (React, Vue):** heavier pages, worse first paint and previews, and a
  client-side router for what is mostly reading.

## Verification

- **The API covers every planned page:** the front-end review checked this (2026-10-11),
  against real JSON from the dev server.
- **`newsreel-web/docs/api.md` matches the code:** rewritten from `ApiController` and
  `dto/Responses.java` at this ADR's date, after ADR-0067. It covers the endpoints,
  parameters and ranges, null fields, errors (`400`, `404`, `406`, `503` with
  `Retry-After`), photo rules and the routing above.
- **Not verified yet:** the proxy rules. They're checked when a host and a proxy are chosen,
  in the deployment ADR.
