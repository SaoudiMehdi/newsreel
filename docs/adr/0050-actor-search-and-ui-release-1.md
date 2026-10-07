# ADR-0050: Search actors from an in-memory index, and add actor, week and about pages

- **Status:** Accepted
- **Date:** 2026-10-08
- **Deciders:** Mehdi SAOUDI
- **Related:** [ADR-0043](0043-read-api-and-page.md) (the read API and its layers), [ADR-0008](0008-cassandra-query-first-data-model.md) (one table per query), [ADR-0046](0046-wikidata-id-as-actor-identity.md) (actor ids)

## Context

The site had one page, Born Today, and no way to reach a given actor. The first release of
the UI adds the sections that need no change to the pipeline:

| Section | Data it needs | Available? |
|---|---|---|
| **Actor page**: profile, links out, full news timeline | `actors`, `news_by_actor` | Yes: `/api/actors/{id}` and `/api/actors/{id}/news` |
| **Birthdays this week** | `actors_by_birthday`, one partition per day | Yes: 7 single-partition reads |
| **Search by name** | All names, matched by prefix | **No**: Cassandra can't answer "name starts with" |
| **About**, with live figures | The index size and freshness | Small: a status endpoint |

Search is the design question. Cassandra's data model is one table per query (ADR-0008),
and a prefix search over ~83k names has no natural partition key. The options:

- **A search table maintained by the pipeline** (e.g. `actors_by_name_prefix`, one row per
  word prefix). That multiplies writes, needs a backfill, and Cassandra still can't rank
  across partitions.
- **A search engine** (Elasticsearch, OpenSearch): a whole new service, with its own memory
  and operations, for 83k short strings.
- **An in-memory index in the read API.** 83k names are a few MB; a full scan of `actors`
  takes seconds.

## Decision

### Search: an in-memory prefix index in the read API

- **`ActorSearchService`** (domain, plain Java) holds every actor's name, broken into
  lower-case, accent-free words, in one sorted array. A query is answered by binary search:
  every query word must start some word of the name, in any order. "hath", "anne hath" and
  "hathaway an" all find Anne Hathaway; "pene" finds Penélope Cruz. Results are ranked by
  notability (Wikipedia sitelinks), then by name.
- **It's rebuilt from `ActorReadStore.allActors()`**, a paged full scan of `actors`, by
  `SearchIndexRefresher`: right after startup, then every `search.refresh-interval`
  (default 15 minutes, `SEARCH_REFRESHINTERVAL`). The build runs on Spring's scheduler
  thread, so startup never waits on Cassandra. Queries keep using the previous index until
  the new one is ready, and a failed refresh keeps the old one.
- **`GET /api/search?q=&limit=`**: `q` is 2 to 60 characters, `limit` 1 to 20 (default 8).

### The other sections

- **`GET /api/birthdays?from=MM-DD&days=7&perDay=8`**: consecutive days, each with its most
  notable actors and no news; one `actors_by_birthday` read per day.
- **`GET /api/status`**: the search index's size and build time, and today's date (UTC),
  for the About page.
- **Pages**, each with clean URLs: `/actors/{Q-id}` (any other id is a 404), `/week`,
  `/about` and `/privacy`.

### The front end

- **Still plain HTML, CSS and JavaScript, with no build step**, served by the read API
  under the strict CSP (no inline code). A shared `site.css` and `site.js` hold the header
  (navigation and the search box), the safe DOM helpers, and the news line; each page adds
  a small script.
- **Text from feeds and Wikidata is only ever inserted as text** (`textContent`). Outbound
  links are built only from validated ids (Q, nm and TMDB ids) and http(s) URLs.
- **The search box follows the ARIA combobox pattern**: arrow keys, Enter and Escape. Its
  requests are debounced, and a stale answer never replaces a newer one.

## Consequences

### Positive

- Every actor has a page, reachable by search, from any other page, or through a shared
  link.
- No pipeline, schema or infrastructure change: one read API release.
- Search is fast (in memory) and tolerant: case, accents, punctuation and word order don't
  matter.

### Negative

- **Search is eventually consistent**: a new or removed actor appears within the refresh
  interval (15 minutes by default).
- **Each read API instance holds the index** (a few MB) and rebuilds it with a full scan of
  `actors`. That's fine for one or a few instances. Many instances, or millions of
  actors, would call for a shared search service.
- Prefix matching only: no fuzzy or typo-tolerant search ("hathway" finds nothing).

### Neutral

- Dates on the week page use the browser's language.

## Alternatives considered

- **A prefix table written by `ActorConsumer`**: multiplied writes and a backfill, and no
  ranking across partitions.
- **Elasticsearch or OpenSearch**: typo tolerance and relevance tuning, but a heavy new
  service for a small dataset. Worth it only if search becomes central.
- **Searching in the browser** (shipping all names to every visitor): a multi-MB download
  per page view.
- **A front-end framework and build** (TypeScript, Vite): kept for when the UI grows. It
  isn't needed for five pages.

## Verification

- `ActorSearchServiceTest`: prefix of any word, all words in any order, case, accents and
  punctuation ignored, ranking with unranked actors last, the limit, empty before the
  first build, and a rebuild that drops removed actors.
- `BornTodayServiceTest`: consecutive days from today or a given day, the per-day cap, and
  no news reads.
- `ApiControllerTest`: the three endpoints and their validation, the clean URLs (and the
  404 for a non-Wikidata id), and every page and script free of inline code and
  `innerHTML`.
- Rendered in headless Edge with the dev server: the actor page (with "Load more"), the
  week, and Born Today with links to actor pages.
- End to end (stage 8): the actor page, 7 days of birthdays, and search finding a real
  actor by name in the full index.
