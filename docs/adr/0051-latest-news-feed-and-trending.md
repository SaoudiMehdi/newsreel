# ADR-0051: A cross-actor news feed and trending actors, from a news_by_day table

- **Status:** Accepted
- **Date:** 2026-10-08
- **Deciders:** Mehdi SAOUDI
- **Related:** [ADR-0008](0008-cassandra-query-first-data-model.md) (one table per query), [ADR-0036](0036-feedpoller-and-newsmatcher.md) (NewsMatcher), [ADR-0039](0039-free-rule-based-role-classifier.md) (subject or mentioned), [ADR-0049](0049-daily-news-backup.md) (backups), [ADR-0050](0050-actor-search-and-ui-release-1.md) (the search index used for names)

## Context

The UI's second release adds:
- **"Latest news"**: every matched article, newest first, whoever it names;
- **"Trending this week"**: the actors most in the news over the last seven days.

Neither query has a table. `news` is keyed by article id, and `news_by_actor` is
partitioned by actor. "All news, newest first" would mean reading every actor's
partition and merging them: tens of thousands of reads per page. Under ADR-0008, a new
query gets its own table.

## Decision

### A `news_by_day` table, written by NewsMatcher

```
news_by_day (day text, publishedAt text, newsId text, title text, link text, source text, actors text,
             PRIMARY KEY ((day), publishedAt, newsId)) WITH CLUSTERING ORDER BY (publishedAt DESC, newsId ASC)
```

- **One partition per UTC day**, newest first within it. A day's news is one
  single-partition read, and a partition holds dozens of rows, never an unbounded
  number.
- **`NewsMatcher` writes it** for every matched article, after `news_by_actor` and
  `news`, as an idempotent upsert on the same key. A replay rewrites the same row.
- **`actors` holds ids and roles only**, as `"Q36301:subject Q123:mentioned"`: subjects
  first, then by id, so a replay writes an identical value. The read API resolves names
  from its search index (ADR-0050), so a renamed actor shows its current name. An actor
  that has left the index keeps its id and has no name.
- **The day** is that of `publishedAt`. If `publishedAt` doesn't start with a date, it's
  the day of the record's Kafka timestamp, so a malformed date never dead-letters an
  article.

### The feed and trending, in the read API

- **`GET /api/news?before=&limit=`**: walks back one day partition at a time until the
  page is full, looking at most 31 days back. `next` is the last item's `publishedAt`,
  the same cursor as an actor's news.
- **`GET /api/trending?days=7&limit=10`**: reads the last `days` partitions and counts
  each actor's articles. Score = 2 × articles about them (named in the headline) + the
  articles mentioning them. The result is cached for 10 minutes: it changes slowly, and
  it costs one read per day.
- **The `/news` page** shows both: trending chips, then the feed grouped by day, each
  article listing the actors it names (subjects in bold).

### Backups

`news_by_day` joins the daily backup (ADR-0049). End-to-end stage 12 empties it with the
other news tables, and checks it's restored.

## Consequences

### Positive

- **Every matched article is reachable** from the site, not only through its actors.
- Each page of the feed is a few single-partition reads. Trending is 7 reads, cached.
- The pipeline change is one extra write per matched article.

### Negative

- **A third copy of each article's headline** (with `news` and `news_by_actor`): more
  writes and storage. At dozens of articles a day, that's negligible.
- **Articles matched before this release aren't in the feed.** There is no install
  outside CI, so nothing to backfill. If needed, resetting `NewsMatcher`'s consumer
  group replays `NewsTopic`'s retention window.
- **The feed stops after 31 empty days**: older news stays reachable through the actor
  pages.
- **Trending is a simple count** over a fixed window. It has no decay, and no
  normalisation for actors who are always in the news.

### Neutral

- The day is UTC, like everywhere in the pipeline, so near midnight an article can sit
  under "yesterday" or "tomorrow" for a reader in another time zone.

## Alternatives considered

- **Merging `news_by_actor` partitions at read time**: one read per actor, so tens of
  thousands of reads per page.
- **A single global partition** ("all news, newest first"): one partition that grows
  forever, with every write going to the same node.
- **Partitioning by week or month**: fewer partitions, but they grow large, and a page
  would still have to skip through them.
- **Storing actor names in the row**: names would freeze at match time, and the pipeline
  would need display names it doesn't keep.
- **A materialised view on `news`**: Cassandra's materialised views are experimental,
  and disabled by default in 4.x.

## Verification

- `ActorRefsTest`: subjects first, then by id; input order doesn't matter.
- `TextValuesTest`: the `actors` column parses in order, and malformed entries are
  skipped.
- `NewsFeedServiceTest`:
  - the feed newest first across days, paged by `before`;
  - an empty day doesn't end the feed, but 31 days do;
  - the trending score, order and limit;
  - the 10-minute cache.
- `ApiControllerTest`:
  - the feed names actors from the index, and an unknown actor gets an id without a name;
  - trending ranks the week;
  - parameter validation;
  - the `/news` route and page, free of inline code.
- Rendered in headless Edge with the dev server: the trending chips, the day headings,
  and subjects in bold.
- End to end:
  - stage 4: `news_by_day` gets rows;
  - stage 8: `/api/news` returns articles with named actors, `/api/trending` ranks
    someone, and `/news` is served;
  - stage 12: `news_by_day` is backed up, emptied and restored.
