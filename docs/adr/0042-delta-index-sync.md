# ADR-0042: Publish only the changes to the actor index, and remove actors who leave it

- **Status:** Accepted
- **Date:** 2026-10-04
- **Deciders:** Mehdi SAOUDI
- **Related:** [ADR-0032](0032-wikidata-actor-index.md), [ADR-0035](0035-qlever-for-the-actor-index.md) (the index), [ADR-0041](0041-daily-index-refresh-in-the-producer.md) (the daily refresh this makes cheap), [ADR-0040](0040-end-to-end-checks-in-github-actions.md)

## Context

Since ADR-0041 the index is refreshed daily, and every refresh republished the **whole**
index:
- **Kafka:** about 80,000 records.
- **Cassandra:** `ActorConsumer` rewrote all of them, about 160,000 writes across `actors`
  and `actors_by_birthday`, taking about 9 minutes at the ~140 actors/s measured in CI.

That's correct, because writes are idempotent upserts, but wasteful: on a normal day only
a small fraction of actors change (new entries, deaths, sitelink counts).

The full republish also had a gap. It could add and update actors but **never remove
them**, which the architecture listed as a known limitation. Someone whose IMDb id was
removed, or who fell under the sitelinks threshold, stayed in the birthday view forever.

`ActorTopic` is compacted and keyed by IMDb id, so it already holds the current index:
exactly the latest version of each actor.

## Decision

**Each sync reads the current index back from `ActorTopic`, compares it with QLever's
answer, and publishes only the difference:**

- **New or changed actors** are published as before.
- **Unchanged actors** aren't published.
- **Actors no longer in the answer** get a **tombstone** (a record with a null value).
  Compaction then drops them from the topic, and the consumers delete them.

The pieces:

- **`ActorTopicSnapshot`** replays `ActorTopic` from the beginning without a consumer
  group and keeps a **64-bit fingerprint** of each actor's index fields (FNV-1a over id,
  name, birth date, death date, Wikidata id, sitelinks, TMDB id). That's about 8 MB for
  80k actors, rather than full objects. Undecodable records count as absent, so they're
  republished.
- **`IndexDelta`** computes the upserts and removals.
- **A guard against mass removal:** if more than `index.maxRemovalPercent` (5%) of the
  current index would leave in one run, the removals are **withheld**, and the run logs an
  error and publishes additions and changes only. A valid but wrong answer (a broken query,
  a Wikidata incident) must not empty the birthday view. Day-to-day departures are far
  below 5%.
- **`IndexSync --full`** republishes everything regardless, for example to rebuild a wiped
  Cassandra.
- **`ActorConsumer`** handles a tombstone: it deletes the actor's `actors_by_birthday` row,
  then its `actors` row. In that order, a crash midway replays and still finds the
  birthday key. The actor's past news in `news_by_actor` is kept as history.
  `NewsMatcher`'s `ActorIndexLoader` already removed tombstoned names from matching.

On a fresh install `ActorTopic` is empty, so the first sync publishes everything, as before.

## Consequences

### Positive

- **A daily refresh costs what actually changed:** typically hundreds of records and
  seconds of writes, instead of 80k records and about 9 minutes.
- **Actors who leave the index are removed** from the birthday view and from matching,
  which closes a known limitation.
- **Verified end to end:**
  - Stage 6 requires the scheduled refresh, which runs minutes after the first full index,
    to report at least 70,000 actors unchanged. A full republish fails that.
  - Stage 7 publishes a tombstone for a real actor born today and checks that both of its
    rows disappear from Cassandra.

### Negative

- **Each sync now reads all of `ActorTopic` first**, about 80k records. That's seconds and
  a few MB.
- **Fingerprints, not full comparisons.** A collision between a real change and the old
  value has odds of about 1 in 10^19 per change. `--full` is the escape hatch if anything
  ever looks stale.
- **Withheld removals need a person.** If 5% genuinely leave at once (a deliberate query
  change, say), someone must run `--full` or raise the limit. The log says so.
- **Removed actors' rows are deleted, not archived.** News already matched stays.

### Neutral

- `ActorTopic`'s compaction now has tombstones to clean up. Kafka's default
  `delete.retention.ms` (24 h) leaves time for every consumer to see them.

## Verification

- `IndexDeltaTest`:
  - a fresh install publishes everything;
  - only new and changed actors are published;
  - every index field counts as a change, and the JSON round trip doesn't;
  - departures become removals;
  - too many removals at once are withheld while changes still go out;
  - the snapshot keeps the latest version and applies tombstones;
  - an empty topic gives an empty snapshot.
- End-to-end stages 6 and 7 (above), checked locally against a stateful fake Docker for a
  passing run and for a non-delta refresh.
