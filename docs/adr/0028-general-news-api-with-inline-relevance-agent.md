# ADR-0028: Source news from a general API, gated by an inline relevance + enrichment agent

- **Status:** Proposed — **not implemented**
- **Date:** 2026-09-27
- **Deciders:** Mehdi SAOUDI
- **Supersedes (on implementation):** [ADR-0015](0015-frequency-based-tag-extraction.md) (fully replaced, not kept as a parallel fallback — this is a full rewrite, not an incremental rollout onto a live system), [ADR-0025](0025-llm-news-enrichment-agent.md) (the async, cache-gated, budget-tracked design — replaced by the smaller synchronous version below, right-sized for the confirmed personal, non-commercial scope)
- **Related:** [ADR-0003](0003-kafka-as-ingestion-buffer.md), [ADR-0009](0009-at-least-once-with-idempotent-upserts.md), [ADR-0013](0013-env-vars-for-secrets.md), [ADR-0014](0014-wall-clock-news-replay-scheduler.md), [ADR-0020](0020-dead-letter-topic.md), [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md), [ADR-0027](0027-tmdb-as-sole-data-provider.md)

## Context

TMDB has no actor-news feature, and the old provider's actor-scoped news endpoint is
being retired along with the rest of that provider
([ADR-0027](0027-tmdb-as-sole-data-provider.md)). A general news search API queried by
actor name is the only realistic remaining source.

Unlike the retired endpoint, a general search is not actor-scoped — it returns anything
matching the name string, including unrelated namesakes (the "Tom Hanks the Ohio
plumber" case). Some relevance decision now has to exist somewhere in the pipeline that
never had to exist before, because the provider used to guarantee it for free.

[ADR-0025](0025-llm-news-enrichment-agent.md) designed a full answer to this — a standing
async consumer, a content-hash cache table, a daily cost budget, dead-letter wiring for
rejected output. That design was sized for commercial volume and commercial stakes. This
project has since confirmed it is staying personal, non-commercial, and small — a dozen
or two candidate articles a day. At that volume, a queue, a cache table and a budget
tracker are pure overhead: the cost of an occasional redundant LLM call on replay is
negligible, and there's no meaningful risk of a runaway spend to guard against with a
formal budget mechanism.

[ADR-0009](0009-at-least-once-with-idempotent-upserts.md)'s idempotent-upsert invariant
still has to hold. An LLM call is not deterministic, so whatever writes the enrichment
fields still needs a stance on what happens when the same article is reprocessed.

## Decision

Fetch candidate news per actor from a general news search API, queried by actor name.
Process each candidate via **one synchronous LLM call made inline inside `NewsConsumer`**
([ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md)) — no separate process, no
standing queue.

**Input to the call:** the actor's known context (name, known-for titles — from the
`actors` table populated by [ADR-0027](0027-tmdb-as-sole-data-provider.md)) and the
candidate article (headline, body).

**Output:** one structured result — `is_relevant` (bool), and if relevant: `entities`,
`summary`, `sentiment`, `category`.

**Storage:** `NewsConsumer` writes only relevant articles, with the enrichment fields **as
plain columns on the `news` row** — no separate `news_enrichment` table, unlike
ADR-0025's design. Because processing is synchronous, an article is never stored without
being enriched first, so there's no "pending enrichment" state to represent.

**Irrelevant articles are simply not stored** — optionally logged for visibility, but
*not* routed to the dead-letter topic. A `false` relevance decision is an expected,
correct outcome of running this feature, not a processing failure; ADR-0020's dead-letter
path stays reserved for actual errors (a malformed model response, an API failure), so it
keeps meaning what it means.

**Idempotency stance:** reprocessing the same article on a Kafka replay
([ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md)'s commit-after-write
pattern) simply re-runs the call and re-writes the same row. The enrichment fields are
**not claimed to be reproducible** — a replay could get slightly different wording — and
that's treated exactly the way [ADR-0015](0015-frequency-based-tag-extraction.md) already
treated `common_words`: a best-effort derived annotation, not a value the correctness
invariant depends on being byte-identical. No cache table is introduced to force
reproducibility; at this volume the cost of an occasional re-call is negligible.

**Secrets:** the news API key and the LLM provider key both follow
[ADR-0013](0013-env-vars-for-secrets.md) — environment variables only.

## Consequences

### Positive

- **No new infrastructure beyond what [ADR-0026](0026-replace-spark-with-plain-kafka-consumers.md)
  already introduces.** The agent is a step inside an existing consumer, not a new
  deployable.
- **One call does two jobs** — disambiguation and enrichment — for one cost.
- **The schema stays simple.** One `news` table, no "is this enriched yet" state to
  reason about anywhere downstream.
- **Directly resolves [ADR-0015](0015-frequency-based-tag-extraction.md)'s documented
  failure mode** (multi-word entities, generic-word dominance) as a side effect of
  solving disambiguation, rather than as a separate initiative.

### Negative

- **No cache means a replay re-spends an LLM call** on already-processed articles rather
  than serving a cached decision — accepted given the confirmed volume, worth revisiting
  if replay ever becomes frequent (e.g. during active development where the topic gets
  replayed often for testing).
- **No async decoupling means a slow or unavailable LLM provider blocks `NewsConsumer`.**
  This reintroduces, at small scale, exactly the coupling
  [ADR-0003](0003-kafka-as-ingestion-buffer.md) exists to avoid at the fetch layer.
  Accepted here because an occasional stall at this volume is a minor inconvenience, not
  an outage — but it is a real, deliberate trade, not a free lunch.
- **A false-positive relevance decision is stored with no review step.** At personal
  scale the consequence is seeing one wrong article in your own feed — low stakes. This
  would need reconsidering the moment the earlier "huge/commercial" direction is ever
  revisited, per the legal-risk discussion already had about defamation exposure at
  scale.
- **The confidence/relevance judgment has no tuning data yet** — the same caveat
  ADR-0025 already carried, unresolved by shrinking the architecture around it.

### Neutral

- `common_words`-style tagging is not kept as a rollout-period fallback the way
  ADR-0025 proposed — this is a full rewrite, not an incremental change to a live system,
  so there's nothing to fall back to during a transition.
- The wall-clock replay scheduling from [ADR-0014](0014-wall-clock-news-replay-scheduler.md)
  is unaffected — it operates on publish-time regardless of which API produced the
  article, so it carries forward unchanged.

## Alternatives considered

### The full ADR-0025 async design (standing consumer, cache table, budget tracker)

Explicitly right-sized down from this in the preceding design discussion — kept as the
documented answer for "what this becomes if volume or stakes grow," not deleted, just not
what's being built now.

### A cheap deterministic keyword pre-filter before ever calling the LLM

E.g. name match plus an entertainment-context keyword ("actor," "film," a known co-star).
A reasonable complement. Not implemented here for simplicity at this volume, but cheap to
add later as a first-pass filter if the candidate-noise rate turns out higher than
expected in practice.

### Route rejected articles to the dead-letter topic for audit

Considered and declined. A relevance rejection is a normal, correct outcome of this
feature running as designed, not a failure — mixing it into a topic reserved for actual
errors would blur what that topic means.

## Verification (once implemented)

- `NewsConsumer` contains no separate process or consumer for enrichment.
- `news` table has `summary`/`sentiment`/`category` as plain columns; no companion
  enrichment table exists.
- No cache table exists.
- **Acceptance test:** feed a namesake-collision article through the pipeline and confirm
  it is never written to Cassandra.

## Notes

If this project ever revisits the "huge" business direction, ADR-0025's fuller design —
cache, budget, async decoupling, and likely a human-review step for low-confidence cases
— is the documented starting point. This ADR is explicitly the small version, not a
replacement of that reasoning.