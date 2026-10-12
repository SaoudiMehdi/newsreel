# ADR-0072: Remove the read API's own pages; newsreel-web is the website

- **Status:** Accepted
- **Date:** 2026-10-12
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0068](0068-front-end-in-newsreel-web-with-astro.md) (the front end, which said a later ADR removes these pages), [ADR-0043](0043-read-api-and-page.md) (the first page), [ADR-0050](0050-actor-search-and-ui-release-1.md), [ADR-0051](0051-latest-news-feed-and-trending.md) and [ADR-0052](0052-on-this-day-from-the-search-index.md) (the pages added since), [ADR-0059](0059-operator-port-for-dead-letters.md) (the operator port), [ADR-0071](0071-deploy-on-one-server-with-compose-and-caddy.md) (the deployment)

## Context

ADR-0068 moved the website to newsreel-web, built with Astro, and kept the read API's own
pages "until Astro reaches parity". It has: newsreel-web's milestones 1 to 3 are merged, and
every page the read API serves has its replacement there.

| Read API page | newsreel-web |
|---|---|
| `/` (born today) | `/` (news first, with today's birthdays) and `/birthdays` |
| `/news` | `/news`, and `/trending` |
| `/week` | `/birthdays` |
| `/on-this-day` | `/on-this-day` |
| `/actors/{id}` | `/actors/{id}` |
| `/about`, `/privacy` | `/about`, `/privacy`, with `/credits`, `/contact` and `/terms` |
| the search box | the search palette and `/search` |

Keeping both has a cost: two versions of every page to keep in step with the API, and tests
and end-to-end checks for pages nobody will visit. In production (ADR-0071) the proxy sends
only `GET /api/*` and `/health` to the read API, so its pages would never be reached anyway.

The site was never deployed, so no public address changes and nothing needs a redirect.

## Decision

**The read API serves the API, `/health` and the operator's dead-letters page, and no
public page.**

- **Removed from `read-api/src/main/resources/static/`:** the seven pages (`index`, `news`,
  `week`, `on-this-day`, `actor`, `about`, `privacy`), their scripts, the shared `site.css`
  and `site.js`, `404.html` and `robots.txt`.
- **Kept:** `dead-letters.html`, `.js` and `.css`, on the operator port only (ADR-0059), and
  `favicon.svg`, which that page uses.
- **The page routes go,** except `/favicon.ico`, which still forwards to the SVG.
- **Every unknown path answers JSON 404,** for browsers too: the HTML 404 page went with the
  site.
- **The security headers stay as they are.** The dead-letters page still needs the strict
  CSP, and they cost nothing on JSON.
- **The end-to-end check** stops fetching `/` and `/actors/{id}` as pages; the API answers it
  already checks cover the same data.

## Consequences

### Positive

- **One website,** in one repository, with one set of templates to keep in step with the
  API.
- **A smaller read API:** no static site, no page routes, no HTML error page.

### Negative

- **Running the read API alone no longer shows a website.** Seeing the pages needs
  newsreel-web's dev server too (its README); the read API's root is a JSON 404.

### Neutral

- The dead-letters page loses its link to the old home page; it is reached directly on the
  operator port, as before.

## Alternatives considered

### Keep the pages as a fallback

They would drift from the API with every change, and the production proxy never routes to
them. Not kept.

### Redirect the old paths to newsreel-web

Nothing was ever public at those addresses, and newsreel-web uses the same paths for the
same content where they overlap. No redirect is needed.
