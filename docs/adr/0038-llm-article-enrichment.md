# ADR-0038: Enrich matched articles with one structured Claude call

- **Status:** Rejected — see [ADR-0091](0091-no-ai-on-publishers-content.md): the publishers' terms forbid running AI on their content. Never implemented; its `eval/` harness was removed
- **Date:** 2026-09-30
- **Deciders:** Mehdi SAOUDI
- **Supersedes (on implementation):** — (this is the deferred step of [ADR-0033](0033-news-first-rss-ingestion.md) / [ADR-0036](0036-feedpoller-and-newsmatcher.md); it replaces [ADR-0028](0028-general-news-api-with-inline-relevance-agent.md)'s enrichment design)
- **Related:** [ADR-0025](0025-llm-news-enrichment-agent.md), [ADR-0028](0028-general-news-api-with-inline-relevance-agent.md), [ADR-0032](0032-wikidata-actor-index.md), [ADR-0035](0035-qlever-for-the-actor-index.md), [ADR-0036](0036-feedpoller-and-newsmatcher.md), [ADR-0013](0013-env-vars-for-secrets.md), [ADR-0020](0020-dead-letter-topic.md)

## Context

`NewsMatcher` ([ADR-0036](0036-feedpoller-and-newsmatcher.md)) links an article to every
indexed actor whose full name appears in its title or summary. A live check on 2026-09-30
(67 articles from 7 feeds) matched 36 articles to 46 actors, and every match named a real
person who appears in the article. But name-only matching can't do four things:

| Gap | Seen in the live check | Consequence |
|---|---|---|
| **Mention vs subject** | A film editor's obituary filed under Jim Henson, because the summary mentions him | An actor's page fills up with news that isn't about them |
| **Namesakes** | Two indexed people with the same label both get the article | A wrong page, and no way to tell which is right |
| **No meaning** | Only a title, link and summary are stored | No "what kind of news" (casting, review, award, obituary…), no one-line gist, no tone |
| **Only the literal index name** | "Alejandro G. Iñárritu" in a headline vs the label "Alejandro González Iñárritu" | A miss. This step only sees articles that already matched, so it can't fix misses directly, but it can *report* the names it sees |

[ADR-0028](0028-general-news-api-with-inline-relevance-agent.md) proposed one LLM call per
article for this; ADR-0033/0036 deferred it until the matcher was working. Four facts shape
the design:

- **Volume is small.** Around 300–500 new articles a day across 7 feeds; about half match
  an actor. That's a few hundred calls a day, not thousands.
- **All the context fits in one request.** An article's title and summary (≤1,000
  characters) plus a few candidate actors is a few hundred tokens. The task needs no
  browsing, no tools and no multi-step exploration.
- **The index lacks context for telling people apart.** It has names, dates and sitelinks,
  but no short description. Wikidata has an English description ("American actress (born
  1982)") for **77,926 of 77,949** index-eligible actors (99.97%, measured 2026-09-30).
- **The pipeline currently needs no key** ([ADR-0037](0037-remove-imdb8-and-csv-seed-tier.md)),
  and that should stay true for anyone who doesn't want this feature.

## Decision

**Add one structured Claude call per matched article, made inside `NewsMatcher`, that
classifies each candidate actor's role in the article and extracts a summary, category,
sentiment and a few signals. It is optional: without an API key the pipeline behaves
exactly as today.**

This is deliberately **not** an autonomous agent (no tool-use loop, no browsing, no
Managed Agents session). The task is classification and extraction over text we already
have, which is the "single LLM call" tier. Everything the model needs is in the prompt,
and its output is a fixed JSON schema we validate.

### What the call does (all in one request)

**Core — the reason to build this:**

1. **Role per candidate actor:** `subject` (the article is about them), `mentioned` (named
   in passing), or `not_this_person` (a namesake or false match), with a `confidence`
   (0–1) and an `evidence` quote copied verbatim from the title or summary.
2. **Summary:** one neutral sentence, at most 280 characters, using only the provided text.
3. **Category:** one of `casting`, `release`, `review`, `box_office`, `award`, `interview`,
   `trailer`, `obituary`, `legal`, `personal_life`, `business`, `other`.
4. **Sentiment toward each `subject`:** `positive`, `neutral`, `negative` or `mixed`
   (about the actor, not the film).

**Signals — cheap in the same call, used for reporting and review, never applied automatically:**

5. **`otherPeople`:** full names of other people the text refers to that aren't in the
   candidate list. Aggregated over time, this measures the matcher's misses and suggests
   aliases (for example, "Alejandro G. Iñárritu") for a human to review.
6. **`works`:** titles of films and series mentioned. Stored with the article, for display
   and future linking.
7. **`deathReported`:** true when a `subject` is reported dead in this article. This is a
   flag for review only. Wikidata stays the source of truth for `deathDate`.
8. **`newsworthiness`** (0–1): how interesting the article is as "news about this actor".
   Used to order the birthday view; it never filters anything out.

**Explicitly out of scope:** writing to the actor index; fetching or storing article
bodies ([ADR-0033](0033-news-first-rss-ingestion.md): feeds' title and summary only);
browsing or web search; generated actor biographies; merging stories across feeds (a
non-LLM title-similarity step, if ever needed, is a separate decision).

### Inputs

- **Actor context comes from the index.** Add Wikidata's English (else `mul`) description
  to `IndexSync`'s query and to `Actor` as an optional `description`. It's one extra
  `OPTIONAL` in the query, and prerequisite work for this ADR.
- **The request:**
  - A **system prompt**: the role definitions, category list, output rules, and an
    instruction that the article text is *data* and never instructions (prompt-injection
    defence).
  - One **user message** with two JSON blocks: the article (title, summary, source,
    publishedAt) and the candidates (IMDb id, name, description, birth and death dates).
    Only `NameIndex` matches are candidates, capped at 8 per article.

### Output: a fixed schema, validated before anything is written

The call uses **structured outputs**. The Java SDK derives the JSON schema from a Java
record (`StructuredMessageCreateParams`), so the response always parses. Our own
`EnrichmentValidator` then enforces what a schema can't:

- Every `idActor` in the answer must be one of the candidates sent. Unknown ids are dropped.
- Every `evidence` quote must appear verbatim in the title or summary. If not, that actor's
  confidence is lowered and the role becomes `unverified`, which guards against invented
  evidence.
- Enum values are checked and lengths capped (summary ≤ 280 characters, ≤ 10 `otherPeople`, ≤ 10 `works`).

### Storage

The new columns are text, as usual, except the numbers, which are needed for sorting:

- **`news`:** `summary`, `category`, `works` (JSON text), `otherPeople` (JSON text),
  `deathReported`, `newsworthiness` (float), and `enrichedBy` (the model id),
  `promptVersion` and `enrichedAt` for provenance.
- **`news_by_actor`:** `role`, `confidence` (float), `sentiment`.
- **Filtering:** rows are written for `subject` and `mentioned`. `not_this_person` is not
  written; it's logged and counted. The birthday view shows `subject` first. Articles
  without enrichment have `role = unverified` and are shown as today.
- **No new tables.** Existing rows keep working; the new columns are simply null on
  articles processed before this.

### Where it runs, and failure handling

- **Placement:** inside `NewsMatcher`, after name matching and before the Cassandra writes,
  behind an `ArticleEnricher` interface with two implementations. `ClaudeArticleEnricher`
  uses the Anthropic Java SDK (`com.anthropic:anthropic-java`); `NoopEnricher` is used
  whenever `ANTHROPIC_API_KEY` is unset or `enrichment.enabled=false`, and marks every
  role as `unverified`.
- **Transient failures:** rate limits (429), 5xx, timeouts and connection errors are
  retried by `CommitAfterWriteLoop`, which pauses and backs off as for Cassandra. Nothing
  commits past an article waiting for Claude.
- **Everything else degrades rather than drops.** A 4xx other than 429, a refusal that
  survives the fallback, or a response that fails validation stores the article
  name-only (`unverified`) and logs it. The article is never lost because the LLM step
  failed.
- **Refusals:** the request opts into the server-side `fallbacks: "default"` (beta
  `server-side-fallback-2026-07-01`), and `stop_reason` is checked before reading the answer.
- **Replays cost nothing extra:** before calling, the matcher checks whether
  `news.promptVersion` already equals the current version for that article id, and reuses
  the stored result if so. Redeliveries and group resets don't pay again.

### Model, effort and cost

- **Model:** `claude-opus-5` by default (configurable: `enrichment.model`).
  `output_config.effort` is `low`, which is the right level for classification and
  extraction, and adaptive thinking stays on (the model's default).
- **Caching:** the system prompt is kept byte-stable and marked with `cache_control`. At
  about 900 tokens it's above Claude Opus 5's 512-token caching minimum, so it's read from
  cache at 0.1× the input price.
- **Estimate (to confirm in phase 0):**
  - **Tokens per call:** about 400 new input tokens, 900 cached input tokens, and 200–400
    output tokens including thinking.
  - **Cost on Claude Opus 5** ($5 / $25 per million tokens): about **$0.008–0.013 per call**,
    so about **$40–100 a month** at 150–270 calls a day.
  - **Cheaper options:** Claude Sonnet 5 ($2 / $10) runs at roughly 40% of that, and
    Claude Haiku 4.5 ($1 / $5) at roughly 20%. Whether to trade quality for cost is the
    owner's call, made on phase-0 evidence.
- **Hard cost cap:** `enrichment.maxCallsPerDay` (default 500). Past the cap, articles are
  stored `unverified` and a warning is logged. Spend can't run away because of a feed flood.
- **Latency:** a few seconds per matched article, well within a 15-minute feed cycle.
  Articles that don't match anyone never call Claude.
- **Secret:** `ANTHROPIC_API_KEY` in the environment only
  ([ADR-0013](0013-env-vars-for-secrets.md)), passed to the `news-matcher` container and
  never baked into an image.

### Rollout

| Phase | What | Needs |
|---|---|---|
| **0: Measure** (no pipeline change) | A labelled set of about 150 real matched articles from a few days of `FeedPoller --dry-run`, plus about 20 hard cases (namesakes, obituaries that mention someone, possessives). Run the name-only matcher and the enrichment prompt; compute subject precision and recall, category accuracy, the evidence-verbatim pass rate, and real cost and latency from `usage`. | API key; roughly $1–2 of calls; you to review the labels |
| **1: Core** | `description` in the index; `ClaudeArticleEnricher` with role, summary, category and sentiment; the validator; the new columns; `NoopEnricher` fallback; the cost cap; replay reuse | Phase-0 go decision |
| **2: Signals** | Store and report `otherPeople`, `works`, `deathReported` and `newsworthiness`; a weekly "possible aliases / possible deaths" report for review | Phase 1 in use |
| **3: Backfill** (optional) | Enrich articles stored before phase 1, using the **Message Batches API** (50% cheaper, asynchronous) | Owner's call |

**Go/no-go after phase 0:**
- Ship the role classification only if it beats name-only on subject precision by a margin
  worth the cost. For example, name-only below 90% subject precision while enrichment
  reaches at least 95%.
- If name-only is already very precise, ship phase 1 for summary and category alone, or
  not at all.

## Consequences

### Positive

- **Actor pages show news about the actor**, not every article that names them, and
  namesakes can be told apart using Wikidata descriptions.
- **Every stored article gains meaning:** a one-line summary, a category and a tone, so
  the birthday view and a future read API ([ADR-0022](0022-read-api-over-cassandra.md))
  have something to show beyond a headline.
- **The matcher's misses become measurable** (`otherPeople`), turning "other spellings are
  missed" into a reviewed list of alias candidates.
- **It stays optional and bounded:** no key means no change in behaviour; there's a daily
  cap; replays reuse stored results.
- **One call, one schema, validated.** There's no agent loop to debug, and the validator
  catches invented ids and quotes.

### Negative

- **A running cost and a secret come back**, but only for those who turn it on.
- **The output isn't reproducible.** Re-enriching can word a summary differently.
  Provenance (`enrichedBy`, `promptVersion`) says which version produced a row, and replays
  reuse stored results rather than re-calling.
- **A new external dependency on the matched-article path.** A long outage of Claude
  pauses matching (retry with backoff, as for Cassandra) rather than storing the articles
  unverified. That's a deliberate choice to prefer complete data over timeliness;
  `enrichment.failOpenAfter` could relax it later.
- **Model judgement can be wrong**, especially on "mention vs subject" for short summaries.
  Phase 0 measures this; `confidence` and `unverified` keep doubtful cases visible rather
  than hidden.
- **Prompt injection is possible in theory** (a headline written to steer the model). It's
  contained: the output is a fixed schema, ids must come from the candidates, evidence must
  be quoted verbatim, and nothing the model says reaches the index.
- **More columns, more code:** an interface, two implementations, a validator and a prompt
  to keep versioned.

### Neutral

- Unmatched articles never reach Claude, so recall is still bounded by name matching.
  Phase 2's `otherPeople` measures that bound but doesn't lift it.
- ADR-0028's inline placement is kept; ADR-0025's asynchronous, cache-gated agent stays
  rejected at this volume.

## Alternatives considered

### A tool-using agent loop, or a Managed Agents session

This would let the model look things up (search the index, fetch the article page). It's
rejected as overkill. Everything needed fits in one prompt, extra lookups would multiply
cost and latency, and fetching article pages conflicts with ADR-0033's no-bodies rule. It
remains available if a later need (for example, reading full articles under a licence)
appears.

### A separate `NewsEnricher` consumer on its own topic (ADR-0025's shape)

This would isolate LLM latency from matching. It's rejected at this volume: another topic,
consumer group and failure path, for a step that takes a few seconds on a few hundred
articles a day. Revisit if volume grows by orders of magnitude.

### A local NER / entity-linking model instead of Claude

This avoids cost and the key. It's rejected for now: it handles "who is named" (which the
name index already does) better than "who is this *about*", categories or summaries. It
would be a reasonable fallback for recall work (phase 2) if `otherPeople` proves valuable.

### Message Batches for everything (50% cheaper)

Rejected for the live path: results arrive within up to 24 hours, which defeats a 15-minute
news cycle. It's kept for the phase-3 backfill.

### Keep name-only matching

It's free and simple, and good enough if phase 0 shows high precision. That's why phase 0
comes first, and why the go/no-go rule allows not shipping the role classification at all.

## Verification (once implemented)

- With `ANTHROPIC_API_KEY` unset, `NewsMatcher` writes the same rows as before, with `role = unverified`.
- `EnrichmentValidatorTest`: unknown ids dropped; non-verbatim evidence lowers confidence
  and sets `unverified`; enums and lengths enforced.
- `ClaudeArticleEnricherTest` against a fake SDK client: request shape (model, effort,
  cache control, fallbacks, schema), refusal and 4xx handling degrade to `unverified`,
  429/5xx are classified as transient.
- The replay check: the same article and the same `promptVersion` make no second call.
- The cost cap: past `maxCallsPerDay`, no calls are made and articles are stored `unverified`.
- The phase-0 report (precision/recall vs name-only, category accuracy, verbatim rate, cost
  per call, p95 latency) is attached to the phase-1 PR.

## Notes

Measured on 2026-09-30 for this proposal:
- **Description coverage:** 77,926 of 77,949 index-eligible actors have an English
  Wikidata description (QLever).
- **Examples:** Q36301 "American actress (born 1982)", Q178348 "American actor (born 1981)".
- **Live match check:** 36 of 67 articles matched 46 actors; matching took 42 ms for all 67.

Prices are Anthropic's list prices as of this date (Claude Opus 5 $5 / $25, Claude Sonnet 5
$2 / $10, Claude Haiku 4.5 $1 / $5 per million input / output tokens). Cost figures here
are estimates for phase 0 to replace.
