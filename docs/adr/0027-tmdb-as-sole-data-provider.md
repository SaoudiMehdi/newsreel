# ADR-0027: TMDB as the sole external metadata provider

- **Status:** Proposed — **not implemented**
- **Date:** 2026-09-27
- **Deciders:** Mehdi SAOUDI
- **Supersedes (on implementation):** [ADR-0011](0011-api-key-pool-rotation.md), [ADR-0012](0012-csv-local-cache-tier.md)
- **Related:** [ADR-0008](0008-cassandra-query-first-data-model.md), [ADR-0013](0013-env-vars-for-secrets.md), [ADR-0014](0014-wall-clock-news-replay-scheduler.md)

## Context

`imdb8.p.rapidapi.com` is an unofficial, third-party reseller of scraped IMDb data. At
personal, non-commercial scope, its main problem isn't cost — it's legitimacy: there's no
reason to keep depending on an unofficial wrapper when a properly documented, free,
non-commercial-licensed alternative exists. TMDB (The Movie Database) covers people,
movies and credits, has real terms of use, and requires only attribution for
non-commercial use.

**A correction discovered while designing this:** the other candidate considered
earlier in this project's discussion — IMDb's own official non-commercial bulk dataset
(`name.basics.tsv.gz`) — only provides birth **year**, not day-precision birthdate. It
cannot drive a "born today" feature at all, which rules it out as a component of this
design regardless of its licensing being perfectly fine. TMDB's `/person/{id}` endpoint,
by contrast, returns a full `birthday` field (`YYYY-MM-DD`) — it's the one source that
actually has what the feature needs.

TMDB has no server-side "list people born on this date" endpoint, so — the same shift
already true of moving off the old provider's `/actors/list-born-today` — the filtering
logic has to move from "ask the provider" to "maintain it yourself": build a local index,
refresh it periodically, filter it locally each day.

The old `actors.max=6` cap existed to bound per-actor lookups against a *monthly-quota*
provider. TMDB's constraint is a *request-rate* ceiling, not a monthly budget, so the
same mechanism doesn't apply — and once metadata comes from a periodically-refreshed
local index rather than a live per-actor call, there's no longer a cost reason to cap how
many actors can be discovered as born today at all.

## Decision

Adopt **TMDB as the sole external metadata provider.** Retire the twelve
`api.actor.*`/`api.movie.*` client classes targeting imdb8; replace with a smaller set of
TMDB clients following the same one-class-per-endpoint pattern and the same
single-choke-point-for-HTTP structure `ImdbApiClient` already established (same shape,
new target).

**Build a weekly-refreshed actor index:**

1. Pull TMDB `/person/popular` (paginated — a few thousand entries).
2. For each: `/person/{id}` (birthday, bio), `/person/{id}/combined_credits`
   (known-for), `/person/{id}/external_ids` (imdb `nm…` id).
3. Upsert into Cassandra `actors` — the refresh job replaces `DataSeedRunner`, pointed at
   TMDB instead of imdb8, run on a schedule rather than manually.

**Daily actor selection becomes a local Cassandra query** — `birthday` month/day match
against today — replacing `ActorBornTodayClient` and its API call entirely.

**Schema:** extend `actors` with `tmdb_id` and `birthday` (full date, `text` — the
all-`text` reasoning of [ADR-0008](0008-cassandra-query-first-data-model.md) still
applies, TMDB's data can have its own gaps). Keep `idActor` as the IMDb `nm…` id, sourced
from `external_ids`, as the primary key — so the rest of the schema and any existing
`nm…`-keyed references stay valid despite the provider changing entirely underneath.

**Retire the multi-key rotation** ([ADR-0011](0011-api-key-pool-rotation.md)). Replace
with a single `TMDB_API_KEY` (env var only, per [ADR-0013](0013-env-vars-for-secrets.md))
plus exponential backoff on a rate-limit response — matching TMDB's actual constraint
shape instead of the old provider's.

**Retire the CSV cache tier** ([ADR-0012](0012-csv-local-cache-tier.md)) entirely. The
Cassandra-backed index replaces its role and is inspectable via `cqlsh` instead of a text
file.

## Consequences

### Positive

- **Removes dependence on an unofficial, questionably-licensed reseller** — a legitimacy
  improvement independent of cost or scale.
- **The daily "who's born today" step becomes free and instant** — a local query against
  data you already have, replacing up to 7 metered calls a day.
- **Removes the artificial `actors.max=6` ceiling and its underlying reason.** The daily
  count now reflects reality — however many of the indexed population actually share
  today's date — rather than a cost-driven cap.
- **Removes the multi-key rotation mechanism and the mutable-static-state correctness
  issue it carried** ([ADR-0011](0011-api-key-pool-rotation.md)'s own documented
  negative). A single key with backoff is simpler and matches TMDB's rate-limit shape.
- **Removes CSV files and the fragility that came with them** — torn writes, positional
  column reads, working-directory-relative paths ([ADR-0012](0012-csv-local-cache-tier.md)'s
  own documented negatives).

### Negative

- **The weekly refresh job is new machinery.** It needs its own scheduling and its own
  failure handling — a failed refresh leaves a stale index rather than crashing anything,
  but a stale index should be monitored, not silently tolerated forever.
- **Coverage changes shape.** The born-today population is now bounded by "popular enough
  to be in TMDB's indexed set," not "everyone in IMDb with a birthday today." At the
  confirmed personal/trivia scope this is an acceptable trade, but it's a real, deliberate
  narrowing worth stating plainly rather than discovering later.
- **No migration path for existing data.** This is a total provider swap; the simplest
  approach is not carrying old `nm…`-keyed rows forward at all rather than trying to
  reconcile them against TMDB's population.

### Neutral

- `external_ids` supplies the IMDb id for free, so the existing key scheme survives the
  provider change unchanged — a continuity property that wasn't guaranteed going in.
- The IMDb bulk dataset, seriously considered earlier in this design process, is not part
  of the final design — ruled out by the birth-date-precision finding above, not by any
  licensing concern (it would have been fine on that front).

## Alternatives considered

### Keep the IMDb bulk dataset as a secondary source (movies, ratings)

Rejected as unneeded complexity: TMDB alone already covers metadata, its own ratings, and
filmography well enough for this scope. A second bulk-file ingestion pipeline for
marginal benefit isn't worth maintaining.

### Query TMDB live for "born today" instead of building a local index

E.g., iterate the full popular-people list daily and filter on the fly. Rejected on cost
and latency: re-fetching thousands of person records every day for a filter that only
needs to be computed once and reused is strictly worse than a weekly refresh plus a daily
local read.

### Keep a multi-key pool against TMDB, matching the old design's shape

Rejected — nothing about a rate-limit-based constraint benefits from multiple keys the
way a monthly-quota provider did. Backoff-and-retry against a single key is the correct
match for this constraint shape.

## Verification (once implemented)

- No reference to `imdb8.p.rapidapi.com` anywhere in either module.
- `actors` table has `tmdb_id` and a day-precision `birthday` column.
- The daily actor-selection step makes no outbound HTTP call.
- No CSV files under `src/main/resources` used for actor caching.

## Notes

The weekly refresh job's own failure handling deserves attention once built — a stale
index degrades gracefully, but a "refresh hasn't succeeded in N days" signal would be
cheap and worth having even without the fuller observability stack
([ADR-0023](0023-observability-stack.md)).