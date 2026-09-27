# ADR-0011: Pool API keys and rotate on rate-limit detection

- **Status:** Accepted
- **Date:** 2026-09-27 (retrospective — decision made during initial development)
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0013](0013-env-vars-for-secrets.md), [ADR-0012](0012-csv-local-cache-tier.md)

## Context

The IMDb Alternative API on RapidAPI is the system's binding constraint. Its free tier
grants a hard monthly request quota per key, and the daily workload consumes requests
quickly:

| Call | Frequency | Requests/day |
|---|---|---|
| `/actors/list-born-today` | once per day, if cache is short | 1 |
| `/actors/get-bio` | per uncached actor | up to 6 |
| `/actors/get-all-news` | per actor, per day | up to 6 |
| `DataSeedRunner` bulk pulls | manual | hundreds in one run |

A single seeding run can exhaust a month's quota. The daily streaming load is modest, but
the pipeline is meant to run unattended — and a quota exhaustion that halts ingestion
silently is a dead pipeline.

The failure mode is what makes this hard. **Exceeding the quota does not return HTTP 429.**
It returns `200 OK` with a JSON body containing a `message` field instead of data. A client
that checks only the status code sees success, parses garbage, and publishes nothing —
looking healthy the entire time.

RapidAPI permits multiple keys per account, and quotas are per key. So the quota ceiling is
`keys × quota` if the client can detect exhaustion and move on.

## Decision

Maintain a **pool of API keys loaded from the environment**, and rotate to the next working
key when a response is detected as rate-limited.

Keys come from `IMDB_API_KEYS` (comma-separated), falling back to `IMDB_API_KEY`
([ADR-0013](0013-env-vars-for-secrets.md)). All HTTP traffic goes through one choke point,
`ImdbApiClient.getResponseApi(String url)`:

1. Issue the request with the current key.
2. `isRateLimited(response)` → `true` if the response is `null`, or `body[0]` is a
   `JSONObject` carrying a `message` field, or any exception was thrown while inspecting it.
3. If rate-limited, `switchApiKey(url)` walks the pool circularly from `index_api + 1`,
   retrying the same URL with each key until one returns unlimited data — then promotes that
   key to current and returns the response.
4. On failure, sleep `api.retry.sleep.seconds` (2 s) and retry, up to `api.retry.max` (3).
5. After exhausting retries, log an error and **return `null`**.

Current key state lives in `public static String API_KEY` / `public static int index_api`.
`work.ApiKeyRotator` provides a standalone health probe over the pool against a fixed test
URL.

## Consequences

### Positive

- **Effective quota is `keys × per-key quota`** with no code change to add capacity — append
  a key to the env var.
- **Silent quota exhaustion is detected**, which is the whole point. A status-code-only
  client would publish nothing and report success.
- **One choke point.** Because all twelve endpoint clients call `getResponseApi`, quota
  handling exists in exactly one place. This is what makes the one-class-per-endpoint
  layout pay off.
- **Rotation returns the response from the successful key**, so the caller gets its data
  rather than an error to handle — the failure is invisible to the twelve clients.
- Keys never appear in source or config ([ADR-0013](0013-env-vars-for-secrets.md)).

### Negative

- **`isRateLimited()` is a body-shape heuristic, and a fragile one.** It assumes the body
  parses as a JSON *array* whose first element is an object with a `message` key. It ignores
  HTTP status entirely, so a genuine 429, a 500, or an auth failure is indistinguishable
  from a quota message. Worse, the `catch (Exception e) { return true; }` branch classifies
  **any** inspection failure as rate-limited — so a legitimate response in an unexpected
  shape triggers a pointless walk through every key. Should key off HTTP 429 and the
  `x-ratelimit-requests-remaining` header.
- **Mutable public static state.** `API_KEY` and `index_api` are `public static`, mutated by
  both `ImdbApiClient.switchApiKey` and `ApiKeyRotator.tryKey`. `getResponseApi` is
  `synchronized` (on the class) and `tryKey` is `synchronized` (on an *instance* — a
  different lock entirely), so the two do not mutually exclude. Safe only because ingestion
  is single-threaded today; a race the moment it is not.
- **Rotation itself consumes quota.** Each probe is a billed request against the key being
  tested. Discovering that all keys are exhausted costs one request per key, per attempt,
  three times over.
- **`getResponseApi` returns `null` on total failure** and callers do not uniformly check
  it. That surfaces as an NPE somewhere downstream rather than a clean "upstream
  unavailable" signal.
- **No backoff.** A flat 2-second sleep, three times. Against a rate limiter this is close
  to useless; exponential backoff with jitter is the correct shape.
- **No exhaustion alert.** All keys dead produces `log.error` and a silently dead pipeline.
- **`ApiKeyRotator` duplicates the rotation logic** with a hardcoded test URL
  (`nconst=nm0001667`) and no retry, and nothing in the streaming path calls it. Dead code
  that will drift.

### Neutral

- Rotation is stateless across restarts: the pool always starts at index 0, so a restart
  re-probes a possibly-exhausted first key.
- No per-key quota accounting. The system cannot report remaining headroom.
- The CSV cache ([ADR-0012](0012-csv-local-cache-tier.md)) is the other half of the quota
  strategy — reduce demand, then multiply supply. Caching is the more effective half.

## Alternatives considered

### A single key with exponential backoff

Simplest, and correct behaviour for a rate limit. Rejected because a *monthly* quota does
not recover on any backoff timescale — waiting does not help. Backoff is the right answer
for throttling, and should be added *alongside* rotation, not instead of it.

### A paid API tier

Removes the problem entirely and eliminates every consequence above. Rejected on cost for a
portfolio project. It is the correct answer for anything real.

### Client-side rate limiting to stay under quota

A token bucket sized to `monthly_quota / days`, plus a persisted counter. Would prevent
exhaustion rather than react to it. Rejected as more machinery than rotation, and it needs
durable cross-restart state. Genuinely better on the merits — the right eventual design is
proactive limiting *plus* rotation as a backstop.

### Cache aggressively and accept the ceiling

Partly done ([ADR-0012](0012-csv-local-cache-tier.md)) and it is the highest-leverage
mitigation. Not sufficient alone: `get-all-news` must be called daily per actor by
definition, so demand has an irreducible floor.

## Verification

- `api/ImdbApiClient.java` — `loadApiKeys()`, `isRateLimited()`, `getResponseApi()`,
  `switchApiKey()`.
- `work/ApiKeyRotator.java` — parallel implementation, hardcoded `TEST_URL`, unreferenced
  from the streaming path.
- `api.retry.max=3`, `api.retry.sleep.seconds=2` in `kafka-producer/config.properties`.
- No key literal anywhere in the source tree.

## Notes

Highest-value cleanups, in order: key off HTTP status and `x-ratelimit-*` headers instead of
body shape; encapsulate the key pool in an instance with a single lock; delete
`ApiKeyRotator` or make it the one implementation; add exponential backoff with jitter.