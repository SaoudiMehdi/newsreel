# ADR-0014: Replay news on a wall-clock schedule

- **Status:** Accepted
- **Date:** 2026-09-27 (retrospective — decision made during initial development)
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0003](0003-kafka-as-ingestion-buffer.md), [ADR-0012](0012-csv-local-cache-tier.md), [ADR-0009](0009-at-least-once-with-idempotent-upserts.md)

## Context

The pipeline is a *streaming* pipeline, but the upstream API is not a stream. It is a
request/response endpoint that returns a **batch** of today's articles for an actor when
asked — every article, at once, with a `publishTime` on each.

That creates a mismatch. A single call to `/actors/get-all-news` returns, say, twenty
articles published between 06:00 and 22:00. Publishing all twenty to Kafka the moment they
are fetched produces one burst at startup and then silence for the rest of the day. The
pipeline would be a batch job wearing streaming clothes: nothing to observe, no steady-state
behaviour, no realistic load profile, and Spark's micro-batching would process the entire
day in one 20-second window.

Polling more frequently does not fix it. The API has no "since T" parameter, so a poll every
five minutes returns the same twenty articles twenty times over, burning quota
([ADR-0011](0011-api-key-pool-rotation.md)) to rediscover what is already known — and the
consumer would then need deduplication.

But the data carries the information needed to reconstruct the stream: each article's
`publishTime` says *when it actually happened*. The arrival pattern can be recovered from the
payload.

## Decision

Fetch once per day, then **replay each article into Kafka at the wall-clock minute matching
its publication time**.

`NewsProducer.run()` implements this as a 1-second polling loop over a
`Map<String, List<News>>` keyed by `"HH:mm"`:

```java
// once per calendar day (SimpleDate change), rebuild the schedule
buildNewsMap(actorIds, currentDate, newsMap);
//   timeKey = news.getPublishTime().split("T")[1].substring(0, 5)
//   newsMap.computeIfAbsent(timeKey, k -> new ArrayList<>()).add(news)

while (running) {
    String timeKey = new SimpleDateFormat("HH:mm").format(new Date());
    if (newsMap.containsKey(timeKey)) {
        for (News news : newsMap.remove(timeKey)) {   // remove → emit once
            producer.send(new ProducerRecord<>(TOPIC, news.getId(), news.jsonAsString()), callback);
        }
    } else {
        Thread.sleep(1000);
    }
}
```

A `SimpleDate` comparison detects the day boundary and triggers a full rebuild: clear the
map, reload actors from CSV, top up from the API if short, re-index news. `newsMap.remove()`
rather than `get()` ensures each minute fires once.

## Consequences

### Positive

- **The pipeline has realistic steady-state behaviour.** Records trickle in across the day,
  so Spark's micro-batches, consumer lag and end-to-end latency are all observable under a
  load profile resembling production rather than a startup spike.
- **One API call per actor per day** — the minimum the endpoint allows. Replay is free.
- **Emission order matches real publication order**, so `publishTime` in Cassandra is
  consistent with Kafka arrival order. A future event-time windowed job would see sane data.
- **Non-blocking loop.** The scheduler only serialises and hands off to an async `send()`;
  parsing and persistence live in the consumers ([ADR-0003](0003-kafka-as-ingestion-buffer.md)),
  so the loop stays responsive to the clock.
- **Graceful shutdown works.** `volatile boolean running`, flipped by a JVM shutdown hook,
  with `flush()`/`close()` in `finally` — the 1-second sleep bounds shutdown latency to about
  a second.

### Negative

- **Articles published before process start are never emitted.** Start at 14:00 and every
  article from 06:00 to 13:59 is already indexed under a minute that will not come round
  again today. The morning's news is silently discarded. **This is the decision's most
  serious flaw** — a "catch-up on start" pass emitting all past minutes immediately would fix
  it in a few lines.
- **A restart re-emits the rest of the day.** The map is rebuilt from the API, so minutes
  already emitted before the restart *and still in the future* fire again. Harmless only
  because writes are idempotent upserts
  ([ADR-0009](0009-at-least-once-with-idempotent-upserts.md)) — this is a direct dependency
  on that decision.
- **Minute granularity means collisions and drops.** Two articles in the same minute are
  emitted together, which is correct. But the 1-second tick can *miss* a minute: if the loop
  is delayed past a minute boundary — a slow API call during a same-tick rebuild, GC pause,
  host suspend — `containsKey` never sees that key and those articles are lost. A
  "less-than-or-equal-to now" sweep would be robust; exact string equality is not.
- **Fragile time parsing.** `getPublishTime().split("T")[1].substring(0, 5)` assumes an
  ISO-8601 `…THH:mm…` shape with no validation. A timestamp without `T` throws
  `ArrayIndexOutOfBoundsException`; one shorter than 5 characters after `T` throws too. Both
  propagate out of `buildNewsMap()` and kill the rebuild for *all* actors.
- **No timezone handling.** `SimpleDateFormat("HH:mm")` uses the JVM default zone while the
  API's `publishTime` carries its own offset. The replay is skewed by the difference between
  them, so "real publication minute" is only true if the two happen to agree.
- **The day-boundary rebuild is synchronous inside the loop.** Up to 7 API calls with 2-second
  retry sleeps block the scheduler for potentially tens of seconds at midnight, which is
  precisely when minutes can be missed.
- **`SimpleDateFormat` is not thread-safe.** Single-threaded today, so latent rather than
  live.

### Neutral

- Replay is a deliberate simulation, not a claim of true real-time. The system's real-time
  property is its *processing* path; ingestion timing is reconstructed. This should be stated
  plainly rather than glossed.
- The 1-second tick is hardcoded, not configuration.
- The same loop also handles daily actor discovery
  ([ADR-0012](0012-csv-local-cache-tier.md)) — two responsibilities in one method.

## Alternatives considered

### Emit everything immediately on fetch

Simplest and loses nothing. Rejected because it collapses the stream into a daily burst,
eliminating the steady-state behaviour that makes the streaming layer meaningful to build,
observe or demonstrate.

### Poll the API frequently and deduplicate

Closest to genuine real-time ingestion — new articles appear within a poll interval. Rejected
on quota: the endpoint has no incremental parameter, so every poll re-fetches the full day.
At a 5-minute interval that is ~290 calls per actor per day against a monthly quota, and it
pushes deduplication into the consumer.

### A proper scheduler (`ScheduledExecutorService`, Quartz)

Schedule one task per article at its exact `publishTime`. Strictly better: no minute
granularity, no missed-tick failure mode, no polling. Rejected at the time as more machinery
than a loop — in hindsight the weakest rejection here, since it removes two of the negatives
above outright and is barely more code.

### Emit with a synthetic delay (uniform spacing across the day)

Spread twenty articles evenly over 24 hours. Rejected: discards the real publication pattern,
so bursty behaviour — the interesting case for a streaming system — is never exercised.

## Verification

- `NewsProducer.run()` — 1-second loop, `newsMap.remove(timeKey)`, `SimpleDate` day-boundary
  check.
- `NewsProducer.buildNewsMap()` — `"HH:mm"` key derivation via `split("T")[1].substring(0,5)`.
- `util/SimpleDate.java` — month/day comparison.
- `ProducerApplication` — shutdown hook → `producer.shutdown()` → `running = false`.

## Notes

Ordered fixes, none needing a new ADR: emit all past minutes once at startup; replace exact
`"HH:mm"` matching with a sweep of all keys ≤ now; validate `publishTime` before parsing and
skip the record instead of failing the rebuild; move the day-boundary rebuild off the
scheduler thread.