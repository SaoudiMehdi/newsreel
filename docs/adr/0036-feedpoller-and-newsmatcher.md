# ADR-0036: Implement ADR-0033 with FeedPoller and a token-sequence NewsMatcher

- **Status:** Accepted
- **Date:** 2026-09-30
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0033](0033-news-first-rss-ingestion.md) (implemented by this record), [ADR-0035](0035-qlever-for-the-actor-index.md) (its query is amended here), [ADR-0014](0014-wall-clock-news-replay-scheduler.md), [ADR-0015](0015-frequency-based-tag-extraction.md), [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md), [ADR-0031](0031-shared-module-owns-wire-codec.md)

## Context

[ADR-0033](0033-news-first-rss-ingestion.md) decided to collect news continuously from
entertainment RSS feeds and match every article against the whole actor index locally,
replacing `NewsProducer`'s per-actor imdb8 calls and wall-clock replay. It left several
choices open, and flagged that matching with one regex per name gets too slow beyond a few
thousand names. The index built by [ADR-0035](0035-qlever-for-the-actor-index.md) has
about 79,700.

Checking the matcher against live data on 2026-09-30 also turned up a gap in ADR-0035's
query. It required an **English** label, but Wikidata now stores a name that is identical in
every language under the `mul` language code, and removes the redundant `en` label. About
5% of well-known actors (104 of 2,068 with 50+ sitelinks) had no `en` label and were missing
from the index. Anne Hathaway was one of them, although she appeared in three of that day's
headlines.

## Decision

**Implement ADR-0033 as `FeedPoller` (producer) and `NewsMatcher` (consumer), matching by
token-sequence lookup; and take the name from the `en` label, falling back to `mul`.**

**Wire model:** `NewsTopic` now carries `com.imdb.common.model.Article` (`id`, `link`,
`title`, `summary`, `source`, `publishedAt`), keyed and identified by the SHA-256 of the
link. `id`, `link` and `title` are required. This replaces the imdb8 `News` shape on that
topic, so the consumer group gets a new name (`imdb-news-matcher`). Old-format records still
in the topic are logged and skipped as undecodable.

**`FeedPoller`** (`kafka-producer`; run by `ProducerApplication`, which no longer runs
`NewsProducer`):
- **Feeds:** `news.feeds`, polled every `news.pollMinutes` (15). The default is the 7
  feeds that answered in the spike: Variety, Deadline, The Hollywood Reporter, IndieWire,
  Collider, Screen Rant and ET Online. EW and People answered 403, and Empire 404.
- **Requests:** conditional (ETag / Last-Modified), so an unchanged feed costs a 304. One
  failing feed is logged and skipped without stopping the others.
- **Parsing:** RSS 2.0 and Atom. The parser refuses DOCTYPEs, so a hostile feed can't use
  XML external entities (XXE). HTML and entities in descriptions are stripped and decoded,
  and summaries are capped at 1,000 characters. RFC 1123 dates are read without their
  (redundant) weekday. Items with no date use the fetch time.
- **Deduplication:** the ids of the last 20,000 published articles are kept in memory, so
  the same items aren't republished every poll. After a restart they're published once
  more, and the upserts absorb that.
- **Checking:** `--once --dry-run` polls once and prints, without Kafka.

**`NewsMatcher`** (`stream-processor`, replaces `NewsConsumer`):
- **The name index** is read into memory from the compacted `ActorTopic`, with no consumer
  group (`matcher.ActorIndexLoader`). Matching starts once the loader has caught up, and the
  index keeps updating after that.
- **Matching** (`matcher.NameIndex`, `matcher.Tokens`): names and text are split into word
  tokens the same way. The matcher then looks up every run of 2–6 consecutive tokens in a
  map, so the cost grows with the article's length, not the number of names. Rules:
  - Case-sensitive, whole words only.
  - Inner apostrophes and hyphens are kept ("Nyong'o", "Canals-Barrera").
  - Periods separate tokens, so "J. T. Walsh" and "J.T. Walsh" match.
  - A possessive "'s" in the text is dropped, so "Pugh's" matches "Pugh".
  - Curly apostrophes count as straight ones.
  - Single-word names are skipped, as ADR-0033 decided.
  - The title and the summary are matched separately, so a name can't span the two.
- **Storage:** matched articles go to `news` (by id) and `news_by_actor`
  (`((idActor), publishedAt DESC, newsId)`). Unmatched articles aren't stored.
- **Failures:** records go through `CommitAfterWriteLoop`, as in `ActorConsumer`.

**Removed:** `NewsProducer`, `ActorProducer` (its producer settings moved to a small
`KafkaProducers` shared by `IndexSync` and `FeedPoller`), `NewsConsumer`, the word-frequency
tags ([ADR-0015](0015-frequency-based-tag-extraction.md)), `stopwords.txt`, and the
`actors.max` and `stopwords.path` settings. The wall-clock replay
([ADR-0014](0014-wall-clock-news-replay-scheduler.md)) is gone with `NewsProducer`.
`newsTable` is no longer created or written, but existing data isn't dropped.

**Amendment to ADR-0035's query:** the name is `COALESCE(en label, mul label)`. This added
867 actors (79,743 instead of 78,876) and costs about 7 s of query time instead of 3.

## Consequences

### Positive

- **The whole news path needs no API key**, and nothing in it costs more per actor.
- **Matching is fast at the index's real size.** Against 78,128 matchable names, 67 live
  articles were matched in 42 ms once the JVM had warmed up (about 1 s on a cold start).
- **Precision was high in the live check.** 36 of 67 articles matched 46 actors, and every
  match named a real person who appears in the article.
- **The imdb8 news and discovery path is gone**, along with its quota, its in-memory
  schedule and its day-boundary logic.

### Negative

- **"Mentions" isn't "about".** An editor's obituary that mentions Jim Henson is filed under
  Jim Henson. It's true, but it isn't really news about him.
- **Namesakes can't be told apart.** Two actors with the same name both get the article.
  ADR-0028's LLM check is still the deferred answer.
- **Other spellings are missed.** Matching uses only the index label: "Alejandro G.
  Iñárritu" in a headline doesn't match "Alejandro González Iñárritu". There are no aliases
  yet.
- **Cold start.** The birthday view only fills in as articles accumulate.
- **Old `NewsTopic` records** from before this change are skipped, with an error logged for
  each, the first time the new consumer group runs.
- **Not run end to end** (no Kafka or Cassandra available to test with, per ADR-0034).
  Parsing, fetching (against a local HTTP server), index loading (`MockConsumer`) and
  matching are unit-tested, and a scratch check ran live feeds against the live index
  without Kafka.
- **The imdb8 clients and the CSV tier are still in the repository.** Nothing in the live
  pipeline reads them any more; removing them is a separate clean-up.

### Neutral

- `ActorTopic` now has one producer, `IndexSync`, because `NewsProducer` no longer
  publishes actors.
- `publishedAt` is ISO-8601 UTC text, which sorts chronologically in `news_by_actor`,
  following ADR-0008's text convention.

## Alternatives considered

### One regex per name (as ADR-0033 described)

Rejected at this index size. The spike took 2.3 s for 5,000 names × 67 articles, and it
grows with the number of names; 79,000 names would take tens of seconds per poll.

### An Aho-Corasick library

Just as fast, but it's a new dependency and needs word-boundary handling on top. The
token-sequence lookup gets the same growth (with article length, not names) using only a
`HashMap`, because names are short (2–6 tokens).

### Matching against an in-memory copy of the Cassandra `actors` table

That would mean two sources of truth. The compacted `ActorTopic` already is the index,
and replaying it is what ADR-0002 prescribes.

## Verification

- `ArticleWireFormatTest`, `FeedParserTest` (RSS with HTML in CDATA, Atom, guid fallback,
  dropped items, date fallback, wrong weekday, summary cap, XXE), `FeedFetcherTest` (304 on
  an unchanged feed, 403 is an error; local HTTP server), `SeenArticlesTest`,
  `NameIndexTest` (real headlines, possessives, initials, apostrophes and hyphens, whole
  words, case, single-word names, renames, namesakes), `ActorIndexLoaderTest` (ready after
  replay, tombstones).
- `cd kafka-producer && mvn exec:java -Dexec.mainClass=FeedPoller -Dexec.args="--once --dry-run"`
  polls the real feeds without Kafka. On 2026-09-30: 7 feeds, 67 articles.
- **Not yet done:** run the stack, then check that
  `SELECT * FROM imdb_keyspace2.news_by_actor WHERE idActor = 'nm0004266' LIMIT 10`
  returns articles.
