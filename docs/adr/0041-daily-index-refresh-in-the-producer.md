# ADR-0041: Refresh the actor index daily inside the producer process

- **Status:** Accepted
- **Date:** 2026-10-04
- **Deciders:** Mehdi SAOUDI
- **Related:** [ADR-0032](0032-wikidata-actor-index.md), [ADR-0035](0035-qlever-for-the-actor-index.md) (the daily index this schedules), [ADR-0033](0033-news-first-rss-ingestion.md) (the producer process), [ADR-0040](0040-end-to-end-checks-in-github-actions.md) (the end-to-end run that checks it)

## Context

ADR-0032 and ADR-0035 designed the actor index as a **daily** snapshot, but nothing ran it
daily. `IndexSync` was a one-shot job; the docs said "run it daily by hand", and the
architecture listed "`IndexSync` isn't scheduled" as a known limitation. Without a
refresh, new actors never appear, deaths and notability changes are never picked up, and
the birthday view slowly drifts from Wikidata.

The options for running something once a day:

- **A host scheduler** (cron, systemd timer, Windows Task Scheduler). Each platform
  differs, it sits outside the repository, and the owner develops on Windows.
- **A separate scheduler container.** That's one more service and image entry for a job
  that runs for about a minute a day.
- **Inside the producer process**, which already runs long-lived (`FeedPoller`) and
  already has the Kafka configuration.

Until recently the third option was unattractive: `IndexSync` needed 512 MB to parse the
index. Since it streams the response, it needs about 48 MB, which fits inside the
producer's existing 256 MB heap.

## Decision

**`ProducerApplication` runs an `IndexScheduler` thread next to `FeedPoller`. It calls
`IndexSync.sync()` once a day at `index.syncTimeUtc` (default 04:00 UTC).**

- **Not at start-up.** The one-shot `index-sync` Compose service still builds the first
  index, and `news-matcher` waits for it (ADR-0040). The scheduler only handles the daily
  refreshes after that.
- **Failures are retried, then left until tomorrow.** If QLever is unreachable, the answer
  is rejected, or Kafka sends fail, it retries after `index.retryMinutes` (60), up to
  `index.retries` (3) times, then waits for the next day. The index already in
  `ActorTopic` stays in use; a bad answer is never published (ADR-0035).
- **The time is in UTC.** The schedule doesn't depend on the container's or host's time
  zone, or on daylight saving.
- **It can be turned off.** `index.schedule=false` disables it, for a deployment that
  prefers a host cron running `IndexSync` directly. The one-shot entry point still exists.
- The Compose service `feed-poller` is renamed **`producer`**, since it now does both jobs.
  `docker compose run --rm index-sync` still forces a refresh at any time.

## Consequences

### Positive

- The index is now actually daily, as ADR-0032 intended, with no host setup on any
  platform.
- Nothing new to deploy: no extra container, image or cron entry.
- **Verified end to end:** the CI run schedules the refresh 5 minutes after start-up, and
  stage 6 of the check waits for the producer to log a successful refresh. The run
  therefore proves the timer fires, the sync works in the container's 256 MB, and it
  publishes.

### Negative

- **Feed polling and the index refresh share one JVM.** A crash in one stops both until
  Compose restarts the container (`restart: unless-stopped`). They run on separate
  threads, and a failed refresh is caught and logged rather than thrown.
- **One refresh a day per producer instance.** If the producer is ever scaled out, every
  instance would refresh. The result is idempotent (the same upserts), just wasteful. A
  single designated instance, or `index.schedule=false` on the extras, is the fix if it
  ever happens.
- The refresh republishes all ~80k actors every day, and `ActorConsumer` rewrites them.
  That's idempotent, but it costs the consumer about 9 minutes at today's write speed;
  making that consumer faster is the next planned change.

### Neutral

- Retry counts and the time are config keys, overridable by environment variables as
  usual (`INDEX_SYNCTIMEUTC`, `INDEX_RETRIES`, …).

## Verification

- `IndexSchedulerTest`: the next run is later today or tomorrow, in UTC whatever the zone;
  daily runs; retries then success; giving up until tomorrow after the last retry;
  stopping during a retry wait.
- The end-to-end workflow's stage 6 (above), checked locally against a fake Docker for
  success, repeated failure, and a run without the override.
