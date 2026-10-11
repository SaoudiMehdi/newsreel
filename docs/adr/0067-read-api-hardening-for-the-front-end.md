# ADR-0067: Read API hardening before the front end: photo deadlines, single-flight caches, JSON errors

- **Status:** Accepted
- **Date:** 2026-10-11
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:**
  - [ADR-0063](0063-trending-movement-and-related-actors.md): trending and related caches;
  - [ADR-0065](0065-actor-photos-from-commons.md): actor photos;
  - [ADR-0043](0043-read-api-and-page.md): the read API.

## Context

Before building the new front end, a senior developer review and a front-end review of the
read API (2026-10-11) found the following, several reproduced with small programs:

1. **A stalled Commons body held its slot forever.** The HTTP client's request timeout covers
   only the wait for the response headers. A body that stalls after them blocked
   `readNBytes` indefinitely, while holding one of the 4 concurrency slots. Four such stalls
   and every photo answered 503 until a restart.
2. **The profile waited on Commons:**
   - on a cold cache, `/api/actors/{id}` waited for the Commons lookup;
   - more than 4 cold views at once got "busy", shown as "no photo" (not cached, so the
     next load could differ);
   - lists didn't say who has a photo, so a grid of `<img>` would have mostly drawn 404s
     and 503s.
3. **Caches rebuilt by every waiting request:**
   - 20 concurrent `trending(7, 10)` calls did 720 day reads instead of 36, and 20
     `related()` calls did 600 instead of 30;
   - trending was cached per `limit`, so each widget size paid a full recompute.
4. **Errors depended on the client's Accept header.** A client accepting only images (a photo
   request for an actor without one) or only HTML (on `/api/news`) got a 500, logged at
   ERROR with a stack trace, instead of the real 404 or 406.
5. **The thumbnails' cache was bounded by count only:** 300 entries of up to 2 MB, in a JVM
   with a 256 MB heap.

## Decision

1. **One deadline per Commons request:**
   - headers and body together must arrive within 8 s (`DEADLINE`), or the exchange is
     cancelled, which closes the connection;
   - the body is read by a subscriber that stops at 2 MB;
   - the concurrency slot is released in every case.
2. **Lookups are single-flight and run in the background:**
   - a file is looked up once however many requests want it;
   - a profile waits at most 1.5 s (`CREDIT_WAIT`), then answers without the photo while the
     lookup finishes and is cached;
   - a photo request waits for the lookup;
   - a request waits up to 2 s (`SLOT_WAIT`) for a free slot before answering busy.
3. **Lists carry `photo`:** born today, the week, on this day, search, trending and related
   entries give the photo's URL when the actor has a Commons file, else `null`. A file Commons
   can't use still answers 404 there, so the front end keeps a fallback image.
4. **Trending and related use a single-flight cache** (`SingleFlightCache`):
   - one caller rebuilds an expired value, while the others get the previous one;
   - only the very first build is waited for;
   - a failed rebuild keeps serving the previous value;
   - trending is cached per number of days, every actor ranked, and `limit` only cuts the
     list.
5. **Every error response sets `Content-Type: application/json` explicitly.** A client
   accepting nothing we produce gets 406 in JSON, without an ERROR log.
6. **Thumbnails are bounded by total size:** at most 300 entries and 32 MB. A single image
   larger than that isn't kept.
7. **Documented:** `previousRank` is the rank among all actors a day earlier, so it can be
   beyond the list (57 in a top 10). `null` means the actor had no news then.

## Consequences

### Positive

- **Photos survive a misbehaving Commons:** no slot is ever stuck, and the profile answers
  within about 1.5 s on a cold cache, however slow Commons is.
- **Bursts are handled:**
  - a page of thumbnails queues briefly instead of failing;
  - concurrent cold requests cost one lookup or one cache build, not one each.
- **Fewer pointless requests:** the front end knows which actors have a photo, and doesn't
  request the others.
- **Errors are clean:** they keep their real status and JSON body, whatever the client asks
  for.

### Negative

- **A cold profile may show no photo** when Commons takes over 1.5 s. The next view has it.
- **A background lookup outlives its request.** It's bounded by the adapter's deadline and
  the concurrency cap.
- **Serving the previous value means trending can be one refresh stale** while it's rebuilt.
- **Trending keeps every ranked actor in memory,** not just the top: a few thousand small
  records.

## Alternatives considered

- **A per-read socket timeout instead of one deadline:** Java's HTTP client has none for the
  body. A total deadline with cancellation is simpler and stronger.
- **Answering the profile from the cache only, never waiting:** every first view would lack
  the photo. Waiting 1.5 s at most catches the usual 200–500 ms lookup.
- **A scheduled refresh of trending and related:** it would also work, but single-flight
  needs no scheduler and costs nothing when nobody asks.

## Verification

- **`CommonsPhotoSourceHttpTest`,** against a local HTTP server:
  - a body stalling after its headers ends at the deadline, not the server's 10 s;
  - twice as many stalls as slots, at once, then 5 normal requests all succeed, so every slot
    came back;
  - a body over 2 MB is refused;
  - a 503 is "unavailable";
  - media types are read without their parameters.
- **`PhotoServiceTest`:**
  - a slow lookup answers the profile within `CREDIT_WAIT`, and is cached for the next view;
  - 10 concurrent views make one lookup;
  - the cache evicts by bytes, the least recently used first, and by count.
- **`NewsFeedServiceTest`:**
  - 20 concurrent `trending` calls read each day once (36 reads), and other limits read
    nothing more;
  - 20 concurrent `related` calls make 30 reads;
  - a shorter limit is the top of the same ranking.
- **`SingleFlightCacheTest`:**
  - a value is kept until it expires;
  - the previous value is served during a rebuild;
  - the first build is waited for;
  - a failed rebuild keeps the previous value;
  - a failed first build fails, then retries.
- **`ApiControllerTest`:**
  - the list entries' `photo` (URL or `null`);
  - a photo request with an image-only Accept header gets a JSON 404;
  - `/api/news` with an HTML-only Accept header gets a JSON 406;
  - a bad id with an image-only Accept header gets a JSON 400.
- **Full build:** 253 tests pass, 128 of them in the read API.
