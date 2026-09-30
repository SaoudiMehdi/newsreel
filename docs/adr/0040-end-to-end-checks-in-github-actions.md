# ADR-0040: Run the pipeline end to end in GitHub Actions

- **Status:** Accepted
- **Date:** 2026-09-30
- **Deciders:** Mehdi SAOUDI
- **Related:** [ADR-0034](0034-docker-compose-kraft-java21.md) (the Compose stack it runs), [ADR-0036](0036-feedpoller-and-newsmatcher.md), [ADR-0039](0039-free-rule-based-role-classifier.md)

## Context

Every component is unit-tested, but the pipeline has **never run end to end**. That's
item 1 of the architecture's known limitations. The reason is practical: the owner's
laptop doesn't have the RAM for Kafka, Cassandra and five JVMs, and the repository had no
CI at all, so not even the unit tests ran on pull requests.

Reading the Compose file for this ADR found a bug that only an end-to-end run shows.
`news-matcher`, `index-sync` and `feed-poller` start together. `ActorIndexLoader`
declared the index "ready" once it had caught up with `ActorTopic` as of its start, which
on a fresh install is empty. The first articles were therefore matched against no names,
committed past and never stored, and `FeedPoller`'s de-duplication meant they were never
sent again.

## Decision

**Add two GitHub Actions workflows, and fix the startup race they exist to catch.**

1. **`ci.yml`:** `mvn clean install` (build and all unit tests) on every push to `develop`
   and every pull request.
2. **`e2e.yml`:** on pull requests and pushes that touch code, the POMs, the Dockerfile
   or Compose, plus weekly (Mondays 05:00 UTC) and on demand. It runs
   `docker compose up -d --build` on a GitHub-hosted runner, then `.github/e2e/check.sh`
   verifies, stage by stage, what lands in Cassandra:
   1. `index-sync` finishes: the actor index was built from QLever and published.
   2. `actors` holds at least 70,000 rows: `ActorConsumer` wrote the index.
   3. `actors_by_birthday` has today's `MM-DD`: the birthday view works.
   4. `news` holds at least one article: the feeds were read and `NewsMatcher` matched.
   5. Every `news_by_actor.role` is `subject` or `mentioned`, and at least one is `subject` (ADR-0039).

   Each stage has its own timeout and error message, and the logs of every service are
   printed, so a red run says which stage broke. The run summary shows the counts.
3. **Startup fix, in two layers:**
   - **Compose:** `news-matcher` now waits for `index-sync` to complete. Articles published
     meanwhile wait in `NewsTopic`.
   - **Code, for setups without Compose:** `ActorIndexLoader` takes a minimum name count
     (`matcher.minIndexNames`, default 10,000). It isn't ready until the index holds that
     many names; meanwhile it keeps reading up to the topic's current end.

## Consequences

### Positive

- **"Does it work end to end?" gets a yes or no on every relevant PR**, without Docker on
  the laptop.
- Pull requests finally run the unit tests.
- The weekly run notices when a live source changes (QLever's API, a feed's URL or format)
  even when nothing is merged.
- A fresh install no longer loses its first batch of articles.

### Negative

- **Actions minutes.** The repository is private: the free plan includes 2,000 minutes a
  month. An end-to-end run is expected to take 10–20 minutes and a CI run about 3.
  Path filters keep the end-to-end job off docs-only PRs. A month of about 20 code PRs
  plus 4 weekly runs is about 500 minutes, well within the allowance. To be measured on
  the first runs.
- **Live dependencies make the job less deterministic.** A QLever outage or a feed
  with no matching article fails it for reasons outside the code. The stage messages
  say so; re-running the job is the first step.
- If `index-sync` fails, `news-matcher` doesn't start until it's re-run (the Compose
  comment gives the command). Before, it started and silently matched nothing.

### Neutral

- The checks read Cassandra through `cqlsh` inside the container: no extra tooling.
- Images are rebuilt on every run (no layer cache). Caching is an optimisation for
  later, if the minutes matter.

## Verification

- `ActorIndexLoaderTest`: with a minimum, the loader isn't ready while the topic is
  still filling, and becomes ready once it's reached.
- `docker compose config -q` passes; `bash -n .github/e2e/check.sh` passes.
- The workflows themselves run for the first time on the pull request that adds them.
