# ADR-0080: What an actor is known for, their awards, and Wikipedia's most read

- **Status:** Accepted
- **Date:** 2026-10-18
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0032](0032-wikidata-actor-index.md) and [ADR-0035](0035-qlever-for-the-actor-index.md) (the actor index), [ADR-0042](0042-delta-index-sync.md) (the delta sync), [ADR-0051](0051-latest-news-feed-and-trending.md) (the feed and trending), [ADR-0079](0079-the-feed-shows-stories-about-an-actor.md) (the feed's rule)

## Context

A strategy review (2026-10-18: product, market and growth agents, checked by the legal and
licensing ones) set the plan: win through search on each actor's page, and bring readers
back with a weekly "Newsreel 10". Actor pages said who someone is in one line, but not what
they're known for. A second review checked which free sources allow commercial use: only
Wikidata, Wikimedia's pageviews (both CC0) and GDELT do; TMDB, OMDb, Reddit, Google News
and the free "where to watch" services don't.

## Decision

- **Known for and awards, from Wikidata.** After the actor query, IndexSync runs two more
  QLever queries (`WikidataCreditsQuery`): the works listing the actor as cast member (P161)
  with at least 20 sitelinks, with the year of their earliest publication date (P577); and
  the awards they received (P166) with at least 10 sitelinks. `CreditsParser` keeps the three
  with the most sitelinks for each actor. Each query takes about 3 s and 3 to 14 MB.
  - They travel on the actor record as `knownFor` (`[{id, title, year}]`) and `awards`
    (`[{id, label}]`), are part of its fingerprint (a new film republishes the actor), and are
    stored as JSON text in two new `actors` columns.
  - Both or nothing: a failed query fails the sync, as a failed actor query does.
  - The read API returns them on `GET /api/actors/{id}`, and `knownFor` on search results.
    No posters, no Wikipedia text, no box office (often sourced from Box Office Mojo).
- **Wikipedia's most read, in the read API.** `GET /api/most-read?limit=10` lists the actors
  most read about on English Wikipedia yesterday (or the day before, until Wikimedia
  publishes): one call to the pageviews `top` endpoint, then about 20 calls to the English
  Wikipedia API to turn titles into Wikidata items, with redirects followed. Only actors in
  the index and not excluded, decided when read. Built in the background at startup and then
  hourly (`MostReadRefresher`), never during a request: a build takes several seconds, longer
  than the site waits. A failed build keeps the last list. The site shows it on
  `/trending` beside the news, never instead of it, with "Source: Wikimedia page views".
- **The public feed pages back 90 days at most.** `/api/news?before=` older than that is an
  empty last page: enough for readers, and the two-year archive (ADR-0077) isn't served in
  bulk to anyone copying publishers' headlines (the licensing check).

## Consequences

### Positive

- Actor pages and search results say what someone is known for and what they've won, which
  helps people find the right person and search engines rank the page.
- A second sign of interest that the news misses: a film on television, a birthday, a clip.
- Every new source is free and allows commercial use; nothing new reaches the browser.

### Negative

- **The first sync after deploy republishes every actor** once, since their fingerprint now
  includes the credits.
- **Three QLever queries a day** instead of one: a QLever outage fails the whole sync.
- **The read API calls Wikimedia** about 21 times an hour, from the scheduled refresh (every
  10 minutes while it fails).

### Neutral

- Candidate news feeds checked on 2026-10-18 for addition: TheWrap's robots.txt disallows
  `/feed/`; EW answers 403 to our reader; Vulture, Empire and Screen Daily have no feed at the
  usual addresses. None was added.
