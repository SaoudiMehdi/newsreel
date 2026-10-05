# ADR-0046: Identify actors by their Wikidata id, not their IMDb id

- **Status:** Accepted
- **Date:** 2026-10-05
- **Deciders:** Mehdi SAOUDI
- **Amends:** [ADR-0032](0032-wikidata-actor-index.md) and [ADR-0035](0035-qlever-for-the-actor-index.md) (the index key and the IMDb-id requirement). Both stay as written and are not edited.
- **Related:** [ADR-0042](0042-delta-index-sync.md) (the delta keyed by actor id), [ADR-0043](0043-read-api-and-page.md) (the API's actor routes)

## Context

The actor index comes entirely from Wikidata, but each actor was identified by their
**IMDb person id** (`nm0004266`):
- the index query **required** one (`wdt:P345`), so an actor without an IMDb id was
  never indexed;
- it was the `ActorTopic` key, the Cassandra primary key in `actors`,
  `actors_by_birthday` and `news_by_actor`, and the id in the read API's routes
  (`/api/actors/nm0004266`).

That ties the project's identity to IMDb, a third-party trademark and a site whose data
this project doesn't use, while the system of record is Wikidata. Wikidata's own item id
(`Q36301`) is stable, CC0-licensed, and is what the index query already groups by.

Measured on QLever on 2026-10-05, with today's other conditions (actor occupation,
day-precision birth date, ≥5 sitelinks, a name label):

| | Actors |
|---|---|
| With an IMDb id required (before) | 80,067 |
| Without it | **83,415** (+3,348, +4%) |

Nothing is deployed yet, so a breaking change of key costs nothing today. After a public
deployment, it would mean migrating stored data and breaking published links.

## Decision

- **The actor id is the Wikidata item id** (`Q…`), everywhere:
  - the `ActorTopic` key and the `Actor.id` wire field;
  - `idActor` in Cassandra (the column name stays; its values change);
  - the read API's routes, which now accept only `Q` followed by digits.
- **The IMDb id becomes an optional attribute.** The query reads it in an `OPTIONAL`
  block, and the wire field `imdbId` and the `actors.imdbId` column carry it when Wikidata
  has one, e.g. for a link out. A malformed IMDb id is dropped; the actor is kept.
- **The `wikidataId` field and column are dropped**: they would only repeat the id.
- **An IMDb id in an API route is rejected** with `400` and a message naming the
  expected form, so an old link fails clearly instead of looking like an unknown actor.

## Consequences

### Positive

- **3,348 more actors** are indexed: those Wikidata knows but IMDb doesn't (or whose
  IMDb id isn't in Wikidata yet).
- **IMDb is no longer part of the data model.** The identity is that of the source, under
  CC0, which matters before the project goes public.
- One identifier fewer: the id and the source's id are the same thing.

### Negative

- **Breaking change for existing data.** An existing install holds `nm…`-keyed records in
  `ActorTopic` and Cassandra. Mixed with `Q…` ones, they would double every actor. The fix
  is a fresh install (`docker compose down -v`, then `up`), which rebuilds everything from
  Wikidata and the feeds; news older than `NewsTopic`'s retention would be lost. No
  install exists outside CI today.
- **API links change** from `/api/actors/nm…` to `/api/actors/Q…`. None are published.
- The evaluation cases already collected under `eval` keep their `nm…` ids. They are
  self-contained (each case carries its candidates and labels), so they still grade.

### Neutral

- Index size grows 4%, which changes neither memory nor timing noticeably.
- The end-to-end checks select actors by the `Q…` pattern; the unknown-actor probe uses
  a `Q…` id.

## Alternatives considered

- **Keep IMDb ids as keys and only rename the project.** This removes the trademark from
  the name but leaves IMDb in the data model, and keeps excluding the 3,348 actors without
  an IMDb id.
- **Key by an internal surrogate id** (a UUID per actor). That needs a mapping table to
  stay stable across daily refreshes, while the Wikidata id is already stable and
  meaningful.
- **Migrate existing data in place** (re-key `nm…` records to `Q…`). There's no
  deployment to migrate; a fresh install is simpler and exercises the normal path.

## Verification

- `WireFormatTest`: golden field names now include `imdbId`, not `wikidataId`; unknown
  fields (including an old `wikidataId`) are ignored.
- `ActorIndexParserTest`: the id comes from the Wikidata entity; an actor without an IMDb
  id is indexed; a malformed IMDb id is dropped and the actor kept.
- `IndexDeltaTest`: a changed IMDb id counts as a change.
- `ApiControllerTest`: `/api/actors/Q36301` returns `imdbId`; `/api/actors/nm0004266` is
  `400` with the expected-form message.
- End to end: stages 2–8 run on `Q…` ids, including the tombstone removal (stage 7) and
  the unknown-actor `404`.
