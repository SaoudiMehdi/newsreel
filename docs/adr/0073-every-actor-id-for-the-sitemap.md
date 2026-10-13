# ADR-0073: Every actor's id, a page at a time, for the site's sitemap

- **Status:** Accepted
- **Date:** 2026-10-13
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0050](0050-actor-search-and-ui-release-1.md) (the in-memory search index), [ADR-0068](0068-front-end-in-newsreel-web-with-astro.md) (the front end), [ADR-0072](0072-remove-the-read-api-pages.md) (newsreel-web is the website)

## Context

Every actor has a page on the website, `/actors/{id}`: about 76,000 of them. Search
engines find a site's pages through its sitemap, and nothing in the API lists every actor.
Without such a list, the site would need one search per name prefix to build its sitemap.

newsreel-web asked for one (request R3 in its `docs/api.md`):

- **a sitemap file holds at most 50,000 URLs,** so the list must come in pages, and the
  sitemap index must know how many pages there are;
- **the order must be stable,** so a page names the same actors from one request to the
  next.

The read API already holds every actor in memory, in rank order, for search (ADR-0050).

## Decision

**`GET /api/actors/ids?page=N` returns one page of 10,000 actor ids, most notable first.**

```
{ "ids": ["Q36301", ...], "page": 0, "pages": 8, "total": 76446, "asOf": "2026-10-13T06:00:00Z" }
```

- **From the search index:** the same snapshot answers the page and its counts, with no
  Cassandra read. The order is the index's: sitelinks, then name.
- **`page`** is 0-based, defaults to `0`, and is a whole number up to 1,000,000; anything
  else is `400`. A page past the end is `ids: []`, not an error.
- **`503` with `Retry-After: 60`** until the index is first built: an empty list would tell
  the site there are no actors.
- **Caching:** `no-store`, like every API answer. The site caches its sitemap for an hour.
- **`/api/actors/ids` doesn't clash with `/api/actors/{id}`:** an actor id is always `Q`
  and digits, and the literal path wins.

## Consequences

### Positive

- **Search engines can find every actor page,** the bulk of the site.
- **Cheap:** a slice of an array already in memory; 10,000 ids are about 120 KB of JSON.

### Negative

- **The order shifts slightly when the index is rebuilt** (every 15 minutes) and an
  actor's sitelinks change. A sitemap can then list an actor twice or miss one until its
  next refresh. Harmless for search engines.

### Neutral

- A new endpoint: older clients are unaffected.

## Alternatives considered

### Ordered by id, with a cursor (`after=Q123`)

Stable across rebuilds, but the sitemap index would have to walk every page to count
them, and the most notable actors would be spread across all files. Not chosen.

### A sitemap built by the read API

The read API would need the site's public address and its URL scheme. Pages belong to
newsreel-web (ADR-0072). Not chosen.
