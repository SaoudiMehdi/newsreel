# ADR-0074: An actor is someone whose description is about acting

- **Status:** Accepted
- **Date:** 2026-10-14
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0032](0032-wikidata-actor-index.md) and [ADR-0035](0035-qlever-for-the-actor-index.md) (the index from Wikidata), [ADR-0042](0042-delta-index-sync.md) (the delta sync, its removals and the removal guard), [ADR-0060](0060-actor-description-and-image.md) (descriptions in the index)

## Context

The index takes every human whose Wikidata occupations (P106) include actor, film actor or
television actor. Wikidata gives no main occupation, and many people known for something else
have acted once: on 2026-10-13, measured on the 77,054 indexed actors, **11,870 (15.4%)** had a
description that doesn't mention acting. Among the most notable: William Shakespeare, Donald
Trump, Picasso, Pope Francis, Shakira, Pelé, Bob Dylan.

They show up as "actors" across the website: born today, on this day, trending, search. A
simulated user test (newsreel-web, 2026-10-13) flagged it: "Why is Paul Simon in birthdays? I
thought this was about actors."

Each person's one-line English description (ADR-0060) names what they're known for: "English
playwright and poet", "American actor and film producer".

## Decision

**Keep a person only if their description mentions acting or a trade close to it:** actor,
actress, performer, comedian, filmmaker, film or television director, presenter, television
personality (whole words, any case). A person without a description is kept: there's nothing
to judge on.

- **Where:** `index.ActingDescription`, applied by `ActorIndexParser` to each row. Left-out
  people are counted apart from invalid rows, and `IndexSync` logs both.
- **Measured on the same 77,054:** 9,064 left out (11.8%). Martin Scorsese, James Cameron,
  comedians and presenters stay; Shakespeare, heads of state, athletes and most singers go.
- **Switching over:** the next sync would remove 11.8% of the index, above the 5% guard
  (`index.maxRemovalPercent`), so the removals are withheld and logged. Once, after reading
  the log, run `docker compose run --rm -e INDEX_MAXREMOVALPERCENT=15 index-sync` to publish
  them. A fresh install has nothing to remove.

## Consequences

### Positive

- **The site is about actors:** birthdays, anniversaries, trending and search stop listing
  poets, presidents and footballers.
- **Simple and testable:** one rule over data the index already holds; no extra query.

### Negative

- **A heuristic on English text.** It can leave out a real actor whose description names
  only another trade ("American singer" for someone who also acts a lot), and keep someone
  whose description mentions acting in passing. Wikidata's descriptions are edited by people,
  so a fix there reaches Newsreel at the next daily sync.
- **News about left-out people is no longer matched** to anyone. That's the intent for an
  actors' site, but stories about, say, a singer's film role lose their link.

### Neutral

- The rule's words are in one place; widening it is a one-line change with a test.

## Alternatives considered

### Keep everyone

No heuristic, but 15% of the site is about people who aren't actors. Not chosen by the owner.

### Acting words only (no close trades)

Leaves out 11,872 (15.4%), including Martin Scorsese, James Cameron and comedians, who are in
the entertainment news as much as actors. Not chosen.

### Require a film or series credit (cast member, P161, on a work)

Closer to "is an actor", but a far heavier query on ~80k people, and singers with one cameo
would still pass. Not chosen.
