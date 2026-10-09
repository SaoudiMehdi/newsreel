# ADR-0065: Actor photos from Wikimedia Commons, served by Newsreel with their credit

- **Status:** Accepted
- **Date:** 2026-10-10
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0060](0060-actor-description-and-image.md) (each actor's Commons file name), [ADR-0043](0043-read-api-and-page.md) (the read API and its strict CSP)

## Context

ADR-0060 stores each actor's Wikidata image (P18): a Wikimedia Commons file name such as
`Anne Hathaway- Press conference ... (cropped).jpg`. The front end needs a photo per actor,
which raises three issues:
- **Licences:** Commons files are free but mostly need attribution (CC BY, CC BY-SA): the
  author, the licence and a link must be shown with the photo.
- **Privacy:** loading images straight from Wikimedia would send every visitor's IP address
  to a third party. The privacy page promises "the pages load nothing from other sites", and
  the CSP allows `img-src 'self'` only.
- **Being a good client:** Wikimedia asks for a descriptive User-Agent and moderate traffic.

A live check of the Commons API (`prop=imageinfo`) on 2026-10-09 showed:
- thumbnails at a requested width are served from `thumb.wikimedia.org`, snapped to a
  standard size (400 becomes 500 px), about 50 KB each;
- the licence, licence URL and author come in `extmetadata`, the author often as HTML.

## Decision

- **Newsreel serves the photo itself:** `GET /api/actors/{id}/photo` returns the thumbnail's
  bytes, with `Cache-Control: public, max-age=604800` (a week). Visitors never contact
  Wikimedia. The CSP and the privacy promise stay as they are, and the privacy page now says
  where photos come from.
- **The credit comes with the profile:** `/api/actors/{id}` gains
  `photo: {url, author, licence, licenceUrl, source}`, or `null`. The front end must show
  the credit with the photo, as text, never as markup.
- **Only usable files are shown:** a JPEG, PNG or WebP image with a stated licence and a
  Commons page. Anything else counts as no photo.
- **A domain service with a port** (`PhotoService`, `PhotoSource`), like the dead letters.
  The HTTP adapter (`CommonsPhotoSource`):
  - fetches only HTTPS URLs on `upload.wikimedia.org` or `thumb.wikimedia.org`, on the default
    port, with no user info, and never follows redirects. The file name comes from our own
    data, never from the request;
  - reads at most 2 MB per answer, and accepts only those three image types;
  - sends at most 4 requests at once (more answer 503 with `Retry-After: 5`), each with a
    5-second timeout and a descriptive User-Agent;
  - reduces the author to plain text: tags removed, entities decoded, at most 200 characters.
- **Bounded caches in the service:**
  - lookups: up to 5,000 files, kept a day, found or not;
  - thumbnails: up to 300, about 15 MB, kept a day;
  - a failed lookup is remembered for 5 minutes. Meanwhile the profile shows no photo and
    the photo answers 503 with `Retry-After: 60`, never a misleading 404.

  So Commons sees at most one lookup and one download per photo a day, per read-API instance.
- **The profile never fails because of Commons:** an outage just leaves `photo` null.

## Consequences

### Positive

- Photos on the front end with correct attribution, no third-party requests from browsers,
  and no change to the pipeline or the tables.
- Commons' load is tiny and bounded; browsers cache each photo for a week.

### Negative

- **The first view of an actor waits for Commons** (one lookup, typically a few hundred ms,
  at most the 5-second timeout). Later views come from the cache.
- **The read API makes outbound HTTP requests** to Wikimedia, a new external dependency.
  It's bounded and fails soft.
- **The caches are per instance and lost on restart:** a restart costs one lookup per photo
  viewed again.
- **Licence data is Commons' own:** if a file's metadata is wrong, so is the credit. The
  `source` link lets anyone check the file's page.

## Alternatives considered

- **Hotlink Commons thumbnails from the browser**: no server work, but every visitor's IP goes
  to Wikimedia, and the CSP and privacy page would have to change.
- **Fetch credits during the daily index sync, into Cassandra**: thousands of Commons calls a
  day for photos nobody views, plus a schema and pipeline change.
- **Store thumbnails in Cassandra or on disk**: durable, but an image store to manage for
  what a day-long memory cache and browser caching already cover.

## Verification

- **`PhotoServiceTest`:**
  - the credit comes from the source;
  - no photo without a file, for an unusable file, or for an unknown actor;
  - one lookup and one download a day;
  - an outage: no photo in the profile, then 503, and no retry for 5 minutes;
  - "busy" isn't remembered as a failure.
- **`CommonsPhotoSourceTest`,** on the shape of a real answer:
  - the thumbnail and credit;
  - an author link reduced to text;
  - missing files, non-photo types, no licence and foreign hosts skipped;
  - the host allow-list against look-alike hosts, other ports, user info and http;
  - entity decoding.
- **`ApiControllerTest`:**
  - the profile's `photo` (or `null`);
  - the photo's bytes, type, week-long caching and `nosniff`;
  - 404 without a photo, 400 for a bad id;
  - 503 with `Retry-After` 60 during an outage and 5 when busy, the profile still 200.
- **Live, once, against Commons** (2026-10-10, a throwaway test, not committed): Anne
  Hathaway's file returned its credit (CC BY-SA 4.0, the photographer's name) and a
  48,177-byte JPEG from `thumb.wikimedia.org`; a file that doesn't exist returned no photo.
