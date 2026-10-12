# ADR-0070: Photos for the actors in the news feed, and a headline for each trending actor

- **Status:** Accepted
- **Date:** 2026-10-11
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0051](0051-latest-news-feed-and-trending.md) (the feed and trending), [ADR-0063](0063-trending-movement-and-related-actors.md) (movement and sparklines), [ADR-0067](0067-read-api-hardening-for-the-front-end.md) (photo URLs in lists), [ADR-0068](0068-front-end-in-newsreel-web-with-astro.md) (the front end)

## Context

The front end's new design (newsreel-web, milestone 2a) asked for two fields, requests R1
and R2 in its `docs/api.md`:

1. **R1: a photo for each actor in a news item.** Articles have no thumbnails. The top
   stories and news cards show the photo of the article's main actor instead. ADR-0067 put
   `photo` on every other list of actors, but not on `actors[]` in `GET /api/news`, so the
   front end couldn't tell which actors have one.
2. **R2: a headline for each trending actor.** Trending cards show a "Why trending" line.
   Without the field, the front end would need one `/api/actors/{id}/news` call per actor:
   10 more calls for one page.

Both are new fields. Old clients ignore them.

## Decision

- **`actors[]` in `GET /api/news` carries `photo`:** `/api/actors/{id}/photo` when the actor
  has a Commons file, else null, exactly as in the other lists (ADR-0067). It comes from
  the in-memory index the feed already reads names from: no extra read.
- **Each trending actor carries `headline: { newsId, title, source, publishedAt }`:** the
  newest article of the period in which the actor is the subject, else the newest that
  mentions them.
  - It is picked during the scoring pass, which already reads every article of the window:
    no extra read.
  - It is cached with the rest of trending (10 minutes).
  - A trending actor always has an article in the period, so it is never null today. It is
    documented as nullable so that can change without breaking clients.

## Consequences

### Positive

- The front end's top stories can show a real photo, and its trending cards say why,
  without more requests.
- No new table, query or cache.

### Negative

- The trending cache holds one article reference per actor in the window. These are the
  articles the scoring pass already reads, so memory grows only slightly.
- "Newest about them" is a simple rule. It can pick a minor article over a bigger one from
  the same day.

## Verification

- **Tests written before the code** (on the old code the service test can't compile, as
  `Trend` has no headline, and the JSON fields are absent):
  - `NewsFeedServiceTest.eachTrendCarriesTheNewestHeadlineAboutThemElseTheNewestMentioningThem`
    (about beats a newer mention; only mentioned gives the newest mention; articles outside
    the window are ignored);
  - `ApiControllerTest.trendingRanksTheWeek` checks the headline's four fields;
  - `ApiControllerTest.listsSayWhichActorsHaveAPhoto` checks the feed's photos, with null for
    an actor the index doesn't know.
- **Then all pass,** with the full read-api build.
