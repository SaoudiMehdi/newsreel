# ADR-0056: Keep each article's first stored time, and page news by (publishedAt, newsId)

- **Status:** Accepted
- **Date:** 2026-10-08
- **Deciders:** Mehdi SAOUDI
- **Related:** [ADR-0009](0009-at-least-once-with-idempotent-upserts.md) (idempotent upserts), [ADR-0036](0036-feedpoller-and-newsmatcher.md) (FeedPoller and NewsMatcher), [ADR-0043](0043-read-api-and-page.md) (the read API), [ADR-0051](0051-latest-news-feed-and-trending.md) (the news feed)

## Context

The architecture and senior developer reviews found two defects with one root: `publishedAt`
is part of the key of `news_by_actor` and `news_by_day` (`PRIMARY KEY ((idActor | day),
publishedAt, newsId)`, newest first).

**Re-published articles were stored twice.** ADR-0009 relies on every write being an upsert
on a stable key. But `publishedAt` isn't always stable for one article:
- `FeedParser` stamps an item with no date with its **fetch time**;
- for Atom, it falls back to `<updated>`, which changes when the article is edited.

`FeedPoller` remembers published ids only in memory. After a producer restart, or once an
id leaves its window, the article is published again, possibly with a new time.
NewsMatcher then wrote **new** rows next to the old ones, so the article appeared twice
in the actor's timeline and the feed, and counted twice in trending.

**Pagination skipped articles sharing a second.** `next` was the last article's
`publishedAt`, and the next page asked for `publishedAt < next`. Any other article in the
same second was never shown. Ties are common: every undated item from one poll gets the
same fetch time. A test with five articles in one second, in pages of 2, showed 2.

## Decision

### An article keeps the time it was first stored under

- Before writing, NewsMatcher reads `news.publishedAt` for the article id. If a time is
  stored, it is reused. Otherwise the article's own time is used, or, for an undated
  item, the time it reached Kafka.
- **`news` is written first**, then `news_by_actor`, then `news_by_day`. Once a time is
  stored, every later write, replay or re-published copy uses it. A crash mid-way leaves
  `news` written, and the replay completes the other rows under the same key.
- **Copies of one article can't race.** NewsTopic is keyed by article id, so all copies
  land in one partition and are processed one at a time.
- The cost is one point read per **matched** article: a few dozen a day.

### Pages continue after the last row, not after its second

- The cursor is the last row's `(publishedAt, newsId)`, the table's two clustering
  columns. `next` is now `"2026-10-04T08:00:00Z~<newsId>"`, and the pages pass it back
  as `before` unchanged.
- **Each page after the first takes two single-partition reads:**
  - the rest of the cursor's own second: `publishedAt = ? AND newsId > ?`, since the
    news id is in ascending order within a second;
  - then older rows: `publishedAt < ?`, for whatever the page still needs.

  A single tuple comparison `(publishedAt, newsId) < (?, ?)` would need both columns in
  the same order. Here one is descending and the other ascending.
- **A bare time is still accepted as `before`**, meaning strictly before it, as before.
  The news id in a cursor must be 64 hex characters, and the time between 1970 and 9999.
  A far-off year used to return a 500.
- **The role filter can now continue past its window.** `/api/actors/{id}/news?role=…`
  reads 500 links per page. When all 500 were read without filling the page, `next` now
  continues after them, instead of ending the list while older matches still exist.

## Consequences

### Positive

- A re-published article updates its rows instead of adding new ones. ADR-0009's
  "replays converge" now holds for re-published copies, not just Kafka replays.
- Every article is reachable by paging, ties included.
- No schema change and no new table.

### Negative

- **The first stored time wins.** If a feed later corrects an article's date, the site
  keeps the first one. For headlines that's the better trade: a moving date would move
  the article between days and pages.
- One extra Cassandra read per matched article, and up to two reads per page instead of
  one.
- **`next` changes format**, from a timestamp to a timestamp and an id. The pages treat
  it as opaque. A client that parsed it as a date must change, although a bare date is
  still accepted as `before`.

### Neutral

- There is no install outside CI, so there are no duplicate rows to clean up.

## Alternatives considered

- **A deterministic time for undated items** (e.g. derived from the id): it would still
  move for Atom `<updated>`, and it would be a fake time on the page.
- **Deleting the old rows when the time changes**: more writes, and a window in which
  the article is missing.
- **Remembering published ids durably in the producer** (a compacted topic or a table):
  more state, and it doesn't cover NewsMatcher replays or an index reset.
- **An offset-based page number**: unstable while new articles arrive, and expensive in
  Cassandra.

## Verification

- `NewsMatcherPublishedAtTest`: the stored time wins over a new or missing one; a new
  article uses its own time, or the record's time to the second.
- `ActorServiceTest` and `NewsFeedServiceTest`: five articles in one second, in pages of
  2, all appear once and in order. Both tests fail with the previous cursor rule (2 of
  5 shown). The role filter continues past a full window of other roles.
- `ApiControllerTest`: `next` is `time~id`, and feeding it back returns the next page; a
  bare time still works; a malformed id and a far-off year are 400s.
- The in-memory store now returns rows in the tables' clustering order, so these tests
  exercise the same ordering as Cassandra.
- **Not verified here:** the two CQL queries against real Cassandra, since there's no
  Docker on this machine. The end-to-end run's read API stage pages real data.
