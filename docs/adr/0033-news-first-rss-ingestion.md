# ADR-0033: Ingest news continuously from RSS feeds and match actors locally

- **Status:** Proposed — **not implemented**
- **Date:** 2026-09-28
- **Deciders:** Mehdi SAOUDI
- **Supersedes (on implementation):** [ADR-0014](0014-wall-clock-news-replay-scheduler.md), [ADR-0028](0028-general-news-api-with-inline-relevance-agent.md) (the per-actor news search, and the inline LLM call is deferred), [ADR-0015](0015-frequency-based-tag-extraction.md)
- **Related:** [ADR-0002](0002-kappa-architecture.md), [ADR-0003](0003-kafka-as-ingestion-buffer.md), [ADR-0008](0008-cassandra-query-first-data-model.md), [ADR-0009](0009-at-least-once-with-idempotent-upserts.md), [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md), [ADR-0031](0031-shared-module-owns-wire-codec.md), [ADR-0032](0032-wikidata-actor-index.md)

## Context

Today's news flow starts from birthdays. Once a day, `NewsProducer` picks up to six actors
born today, asks the imdb8 provider for each one's news, and replays those articles into
Kafka at their original publish time ([ADR-0014](0014-wall-clock-news-replay-scheduler.md)).
[ADR-0028](0028-general-news-api-with-inline-relevance-agent.md) proposed keeping that
shape: search a general news API by each actor's name, then run an LLM call on every
article to judge its relevance.

The data-source spike on 2026-09-28 (see **Notes**) tested the pieces of that plan:

- **Actors born today are almost never in today's news.** Ten entertainment RSS feeds gave
  67 current articles. None mentioned any of the 266 actors born that day; the one hit
  ("Jinny") was a false positive from a one-word name. Starting from birthdays produces
  close to nothing.
- **Free per-actor news search isn't viable.** GDELT's DOC API refused 8 of 9 queries with
  HTTP 429, even after a one-minute cooldown and 20 s between requests. NewsAPI.org's free
  tier is licensed for development only, with a 24 h delay and 100 requests a day. The
  remaining options are paid, which is out of scope for a personal, non-commercial project.
- **Bulk feeds matched locally are accurate.** Matching the same 67 articles against a
  5,000-name index found 34 people in 28 articles. All 25 sampled matches named the right
  person (24 multi-word names, plus "Madonna"). One-word names are where the risk is: the
  only false positive in the whole spike was one ("Jinny", among today's actors).
- **Feeds are shallow.** A feed shows about its latest 10 items, and 3 of the 10 feeds
  tried refused the request or no longer existed (403 ×2, 404). Collecting news means
  polling regularly and keeping the history, not fetching once a day.

## Decision

**Ingest news continuously from a curated list of entertainment RSS feeds, and match every
article against the whole actor index locally ([ADR-0032](0032-wikidata-actor-index.md)).
"Born today" becomes a read over the collected history, not a trigger for fetching.**

**`FeedPoller`** (producer side, replaces `NewsProducer`):
- Polls each feed in `news.feeds` (config) every `news.pollMinutes` (default 15).
- Makes conditional requests (`ETag` / `If-Modified-Since`) with a descriptive
  `User-Agent`, and logs a feed that returns 4xx without retrying it in a tight loop.
- Publishes each item to `NewsTopic`, keyed by `sha256(canonical link)`, with `id`,
  `link`, `title`, `summary` (the feed's description, HTML stripped), `source` and
  `publishedAt`.
- **Stores no article bodies.** Only what the feed itself publishes: title, summary and
  link. Copying full articles is a copyright question this project doesn't need to answer.
- Has no in-memory schedule and no day-boundary logic. Replaying articles at their publish
  time ([ADR-0014](0014-wall-clock-news-replay-scheduler.md)) existed to fake a stream from
  a daily batch; polled feeds are a real stream.

**`NewsMatcher`** (consumer side, replaces `NewsConsumer`):
- Builds its name index in memory from the compacted `ActorTopic` (ADR-0032). It reads the
  topic from the beginning at startup, then applies updates as they arrive.
- **Matching rule v1:** the actor's full name appears case-sensitively in the title or
  summary as a whole word or phrase. **Names made of a single word are not matched in v1**,
  because the spike's only false positive was one ("Jinny"). This deliberately gives up
  some true matches ("Zendaya", "Madonna") to keep precision high.
- Writes each matched article to `news` (by `id`) and to `news_by_actor`
  (`PRIMARY KEY ((idActor), publishedAt, newsId)`, with `publishedAt` descending). An
  article that mentions three actors produces three `news_by_actor` rows.
- **Articles that match no one are not stored.** They stay in `NewsTopic` until its
  retention period ends, so growing the index and resetting the consumer group re-matches
  the backlog. This is [ADR-0002](0002-kappa-architecture.md)'s reprocessing model, used
  on purpose.
- Commits offsets after writing, as in [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md).
  Writes are upserts, so re-processing an article gives the same rows
  ([ADR-0009](0009-at-least-once-with-idempotent-upserts.md)).

**The birthday view** is two reads: `actors_by_birthday` for today (ADR-0032), then the
latest N rows of `news_by_actor` for each of those actors. Where it's served from (a CLI
for now, the read API of [ADR-0022](0022-read-api-over-cassandra.md) later) is out of scope
here.

**Not carried over:**
- [ADR-0015](0015-frequency-based-tag-extraction.md)'s word-frequency tags
  (`common_words`), a placeholder that ADR-0028 already planned to replace. The feed's own
  summary replaces it.
- [ADR-0028](0028-general-news-api-with-inline-relevance-agent.md)'s LLM relevance call.
  It's **deferred, not rejected**: it can be added later as a step inside `NewsMatcher` if
  measured precision turns out to be poor. Nothing in this design blocks it.

**The wire-format model** for articles lives in `imdb-common`, with its codec and golden
test ([ADR-0031](0031-shared-module-owns-wire-codec.md)), replacing the current `News`
fields.

## Consequences

### Positive

- **Cost grows with the number of feeds, not the number of actors.** Tracking 100,000
  actors costs the same number of requests as tracking 6.
- **No API keys, no quotas, and no paid provider** anywhere in the news path.
- **A real stream.** Articles reach Kafka within one poll interval of being published, and
  the producer holds no state.
- **"News by actor" becomes a query**, which fixes the first item in
  [architecture §12](../architecture.md#12-known-limitations) (known limitations).
- **Re-matching is free**: grow the index, reset the consumer group, and the retained
  backlog is matched again.
- **Every part scales independently.** More feeds means more pollers. More articles means
  more `NewsTopic` partitions and `NewsMatcher` instances, which are stateless apart from
  an index they rebuild from Kafka.

### Negative

- **Cold start.** On day one, most actors born today have no stored news. The birthday view
  improves as history builds up over weeks; it's never as immediate as per-actor search
  would be.
- **Coverage is limited to the chosen feeds.** Those are English-language entertainment
  trade press. An actor who is mostly covered elsewhere, or in another language, will be
  under-represented.
- **Matching will miss some articles and wrongly match others.** Nicknames and alternative
  spellings are missed (there are no aliases, per ADR-0032). Different people who share a
  name are confused (with no LLM call to tell them apart). One-word names are skipped.
- **The feed list needs maintenance.** Feeds move, start blocking, or are dropped (3 of 10
  failed on the first try). Someone has to notice and update `news.feeds`.
- **Content depth is limited** to what feeds publish: usually a title and a sentence or two
  of summary.
- **Naive matching slows down as the index grows.** In the spike, 5,000 names × 67 articles
  took 2.3 s with one regex per name. Beyond a few thousand names, `NewsMatcher` needs a
  multi-pattern matcher such as Aho-Corasick. That change stays inside one class.

### Neutral

- `NewsTopic` keeps its name but carries raw feed items, not per-actor news. The actor link
  is made downstream, which reverses the current producer-side join.
- `newsTable` is replaced by `news` + `news_by_actor`. It holds no data worth migrating,
  because it can be rebuilt by replaying.
- `actors.max` and the daily "top up from the API" step disappear; there's nothing to cap.

## Alternatives considered

### Search news per actor ([ADR-0028](0028-general-news-api-with-inline-relevance-agent.md))

This is the direct replacement for today's flow. Rejected on evidence. The free options are
rate-limited (GDELT: 8 of 9 queries refused) or licensed for development only (NewsAPI),
and every query targets actors who, as the spike showed, mostly have no news that day. It
would also cost one request per actor every day, the scaling pattern this project is moving
away from.

### Keep birthday-first, but switch to a paid news API

It would work, and articles would appear on day one. Rejected because the project stays
personal and non-commercial, and a paid dependency would be the only thing in the stack
that costs money.

### Google News RSS search per actor

Free, and it returns per-actor results. Rejected: it's per-actor again, its terms for
automated use are unclear, and it rate-limits scripted traffic.

### Keep the LLM relevance call from day one ([ADR-0028](0028-general-news-api-with-inline-relevance-agent.md))

It would tell apart people who share a name and could add summaries. Deferred rather than
adopted: the spike's precision on multi-word names didn't show a problem big enough to
justify an extra provider, an extra key and a call per article. It can be added later
without changing the design.

### Poll GDELT's bulk data files instead of its API

GDELT publishes its full event and article stream as 15-minute files, which avoids the API
rate limit. Rejected for v1: it's global, general news at a volume far beyond entertainment
coverage, which means a much heavier matcher for a small gain. It stays the obvious next
source if the curated feeds prove too narrow.

## Verification

- `FeedPoller` has no `Map` keyed by `"HH:mm"` and no day-boundary logic. A restart loses
  nothing that isn't simply fetched again on the next poll.
- `NewsTopic` records are keyed by a link hash. Polling the same feed twice produces no
  duplicate `news` rows.
- `SELECT * FROM news_by_actor WHERE idActor = 'nm…' LIMIT 10` returns that actor's
  latest articles.
- One-word names in the index produce no `news_by_actor` rows.
- After changing the index threshold, resetting the `NewsMatcher` consumer group and
  replaying the retained `NewsTopic` produces the new set of matches.

## Notes

**Spike evidence, 2026-09-28** (throwaway code, not in the repository):

| Feed | Result |
|---|---|
| variety.com, deadline.com, hollywoodreporter.com, indiewire.com, collider.com, screenrant.com | 200, 10–12 items each, all with descriptions |
| etonline.com | 200, 3 items |
| ew.com, people.com | 403 |
| empireonline.com | 404 |

| Measure | Result |
|---|---|
| Articles collected (one poll) | 67, no duplicate links |
| Matches for the 266 actors born that day | 0 correct, 1 false positive (one-word name) |
| Matches against a 5,000-name index | 34 people in 28 of 67 articles; all 25 sampled matches named the right person (24 multi-word, 1 one-word) |
| Naive matching time, 5,000 names × 67 articles | 2.3 s |
| GDELT DOC API, per-actor queries | 8 of 9 refused (HTTP 429), including at 20 s spacing after a 60 s cooldown |

The one GDELT query that succeeded (a deceased actor) returned no articles.
