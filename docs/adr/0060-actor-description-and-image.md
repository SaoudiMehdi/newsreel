# ADR-0060: Carry each actor's Wikidata description and Commons image through the index

- **Status:** Accepted
- **Date:** 2026-10-09
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0032](0032-wikidata-actor-index.md) and [ADR-0035](0035-qlever-for-the-actor-index.md) (the index and its query), [ADR-0046](0046-wikidata-id-as-actor-identity.md) (actor identity), [ADR-0042](0042-delta-index-sync.md) (delta sync)

## Context

The front-end review found that actors have **no one-line description**. A name alone
doesn't say who someone is ("Chris Miller" the animator, or the director?), and the
description is the subtitle every card, search result and actor page needs. It also found
**no image** anywhere, the biggest visual gap.

Wikidata has both:
- `schema:description`, a short English description such as "American actress (born
  1982)";
- `P18`, an image on Wikimedia Commons.

The index query (ADR-0035) fetched neither. The eval tool fetched descriptions with a
separate query, but production never kept them.

Before changing the query, it was run live against QLever with both fields added:

| | Before | With description and image |
|---|---|---|
| Rows | 83,435 | 83,435 (the `OPTIONAL`s add none) |
| Time | ~10 s | 11–15 s |
| With a description | — | 83,392 (99.9%) |
| With an image | — | 56,886 (68%) |

## Decision

- **The index query adds two `OPTIONAL`s**: the English `schema:description` and
  `wdt:P18`. With `SAMPLE` and `MIN`, there is still one row per actor.
- **The image is kept as the Commons file name**, e.g. `Tom Hanks at the Elvis Premiere
  2022.jpg`, decoded from the `Special:FilePath` IRI Wikidata returns. It is
  percent-decoded only, since a literal `+` is part of a name. Anything else, or a name
  containing `/`, is dropped. Descriptions are trimmed and capped at 250 characters.
- **Both are optional fields of the ActorTopic record** (`description`, `image`). A record
  without them still decodes, and older consumers ignore unknown fields.
- **`ActorConsumer` stores them in `actors` and `actors_by_birthday`.** The latter feeds
  born-today, whose cards need both. `TableCreator` adds the columns to existing tables.
  As for every optional field, a record without them never erases stored values.
- **The read API returns the description** wherever an actor appears: born-today,
  birthdays, on this day, search hits, the actor endpoint and trending. It also keeps it
  in the in-memory index. The current actor page and search box show it.
- **The image file name is stored but not served yet.** Serving photos is the next
  decision: the browser mustn't load them from Wikimedia (the privacy promise and the CSP
  forbid it), and each needs its licence and author shown.
- **No separate backfill.** The delta sync compares each actor's full record, so the first
  daily refresh after deployment republishes every actor once with the new fields.

## Consequences

### Positive

- Every actor gets a "who is this" line, from the same daily query, at no extra request.
- The data for actor photos is in place for the next step.

### Negative

- **The first refresh after deployment republishes the whole index** (~83k records), a few
  minutes of extra Kafka and Cassandra writes, once.
- The response is larger (about 53 MB instead of about 30), still parsed as a stream.
- Descriptions are Wikidata's, in English only, and sometimes odd: some actors are
  described by another career ("40th President of the United States").

## Alternatives considered

- **A second query for the details**: two requests to keep consistent, for nothing the
  `OPTIONAL`s don't already do.
- **Fetching descriptions per actor at page time**: a request to Wikidata per page view,
  from the browser or the server. Slower, and a dependency at read time.
- **Storing the full Commons URL**: longer, and tied to one URL form. The file name is
  the stable key Commons uses.

## Verification

- **The query against live QLever:** 83,435 rows in 11 s, 99.9% with a description and 68%
  with an image.
- **`IndexSync --dry-run` with the new code:** all 83,435 actors parsed, with descriptions
  and decoded file names.
- **`ActorIndexParserTest`:**
  - a row with both fields;
  - file names percent-decoded only (`+`, quotes, accents);
  - non-Commons IRIs and `/` rejected;
  - descriptions trimmed and capped.
- **`WireFormatTest`:** the round trip under the wire names; an older record decodes with
  both null.
- **`ActorConsumerUpsertTest`:** both fields bound, and unset when absent.
- **`ApiControllerTest`:** the description on the actor endpoint (null when absent), search,
  born-today and trending.
- **End to end (stage 8):** born-today has actors with a description, which proves the
  path from Wikidata to Kafka, Cassandra and the API.
