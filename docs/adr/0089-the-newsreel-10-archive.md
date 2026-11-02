# ADR-0089: The Newsreel 10's archive, recomputed per week, not stored

- **Status:** Accepted
- **Date:** 2026-11-02
- **Deciders:** Mehdi SAOUDI
- **Related:** [ADR-0055](0055-trending-favours-recent-and-unusual-news.md) (the trending score), [ADR-0063](0063-trending-movement-and-related-actors.md) (rank and movement)

## Context

The ideas council (2026-10-31) asked for a permanent page for each week's Newsreel 10, "built
at request time so removals still apply": a stored snapshot would keep an actor who asked to
be removed on every past week.

The ranking is a pure function of `news_by_day`, which keeps two years, and of the moment it's
scored at. So a past week can be ranked again at any time, exactly as it closed.

## Decision

- **`NewsFeedService.week(monday, limit)`** ranks the 7 days from a Monday, scored at the
  week's last instant (Sunday 23:59:59.999 UTC), with the same score, decay and 28-day
  baseline as `/api/trending`. Each actor's `previousRank` is their rank the week before.
- It answers only for a Monday whose week is over, and within the two-year archive (104
  weeks); anything else is null. Each week's full ranking is cached 6 hours (it hardly
  changes); hidden actors are filtered when it's read, so a removal applies at once.
- **`GET /api/trending/week?week=2026-W44&limit=10`** (`limit` 1 to 30) returns `week`,
  `from`, `to` and the actors, shaped like `/api/trending`'s. A malformed week is a 400, a
  week not over or outside the archive a 404.

A week costs 35 partition reads the first time it's asked for, then nothing for 6 hours. No
table, no pipeline change.
