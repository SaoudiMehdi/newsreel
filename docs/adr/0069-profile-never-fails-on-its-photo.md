# ADR-0069: A profile never fails because of its photo, and a failed cache build releases its waiters

- **Status:** Accepted
- **Date:** 2026-10-11
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0067](0067-read-api-hardening-for-the-front-end.md) (the hardening these fix), [ADR-0065](0065-actor-photos-from-commons.md) (actor photos)

## Context

A second senior developer review (2026-10-11) of ADR-0067's changes found two defects, both
reproduced with throwaway programs:

1. **A regression: a busy photo lookup turned the whole profile into a 503.** ADR-0067's
   single-flight `await()` rethrows a lookup's exception. `PhotoService.credit()` no longer
   caught it, so a `BusyException` reached `GET /api/actors/{id}`, which answered 503. Before
   ADR-0067, `credit()` caught it and answered without the photo, as its Javadoc still said.

   This matters more now that list entries carry photo URLs: one list page makes the
   browser request many photos at once, which can fill the 4 Commons slots. A profile opened
   during that burst failed.
2. **An `Error` in a `SingleFlightCache` build left its waiters blocked forever.**
   - Only `RuntimeException` completed the shared future; an `Error` (e.g.
     `OutOfMemoryError` while counting 30 days of co-mentions) skipped that.
   - The callers already waiting on the first build, in `join()` with no timeout, never
     returned.
   - Every request to `/api/trending` or `/api/actors/{id}/related` would then hang.

## Decision

- **`credit()` never throws.** Any `PhotoSource.UnavailableException`, busy included, means
  "no photo this time": the profile answers 200 with `photo: null`. The photo endpoint keeps
  answering 503 with `Retry-After`, which is right for an image.
- **A `SingleFlightCache` build that throws anything completes its shared future with it,**
  an `Error` too, so waiters are released and see the same failure. The previous value is
  still served when a rebuild throws a `RuntimeException`. An `Error` is rethrown, never
  hidden behind a stale value. The next call builds again.

## Consequences

### Positive

- A profile's status no longer depends on Commons, whatever the load.
- A failed build can't freeze the trending or related endpoints.

### Negative

- A profile opened during a burst of photo requests shows no photo. The next view has it,
  as with a slow lookup (ADR-0067).

## Verification

- **The new tests were written first and failed on the old code,** with exactly the reported
  symptoms:
  - `PhotoServiceTest.aBusyLookupLeavesTheProfileWithoutAPhotoInsteadOfFailing` threw
    `BusyException`;
  - `ApiControllerTest` got `503` for a profile while busy;
  - `SingleFlightCacheTest.anErrorInTheFirstBuildReleasesItsWaiters` timed out, with the
    waiter still blocked.
- **With the fixes, all three pass:**
  - the profile is 200 with `photo: null`, and busy isn't remembered;
  - the waiter gets the `StackOverflowError` at once, and the next call builds again.
- **Full build:** 255 tests pass.
