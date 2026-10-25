# ADR-0084: What ranks "known for" and awards, and the longest name wins

- **Status:** Accepted
- **Date:** 2026-10-25
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0080](0080-known-for-awards-and-most-read.md) (known for and awards), [ADR-0033](0033-news-first-rss-ingestion.md) (matching)

## Context

A visitor test (2026-10-25, a film fan) found facts no fan would accept:

- Sylvester Stallone was "known for" *Men in Black*, where his face is glimpsed on a screen,
  and Brad Pitt for *Friends*. ADR-0080 ranked works by sitelinks alone, and Wikidata lists
  a cameo as cast member (P161) like a lead, without a qualifier.
- Awards included "Time 100", "Sovereign Military Order of Malta" and, once the first fix
  ranked awards given for a work first, Razzies.
- A Dracula story about Francis Ford Coppola was also linked to Francis Ford, a silent-era
  actor: the matcher matched every run of words, so a name inside a longer one matched too.

## Decision

- **Known for** ranks a work by what Wikidata says about the actor: first the works cited in
  their awards and nominations ("for work", P1686, on P166 or P1411), then the works named as
  their notable works (P800), then the best known (sitelinks), as before.
- **Awards** keep only items classed as an award (P31/P279* Q618779), never an "award for
  worst" (Q97597352), and rank those received for a work (P166 with P1686) first.
- The three rankings are three small QLever queries (`citedWorks`, `notableWorks`,
  `awardsForWork`, under 2 s each), merged in IndexSync. Folded into the known-for query
  they took QLever past its time limit (504). Like ADR-0080's queries, a failed one fails the
  sync.
- **Matching** reads left to right and keeps the longest name at each position; its words
  aren't read again. "Francis Ford Coppola" is one person.

## Consequences

- On 2026-10-25's data, known-for changes for about 2,160 of 34,554 actors: Stallone becomes
  *Rocky · Rambo II · Rambo III*, Richard Harris *Gladiator · Camelot · This Sporting Life*,
  Brad Pitt *Inglourious Basterds · 12 Years a Slave · Once Upon a Time in Hollywood*.
- Wikidata's own mistakes stay: Sandra Hüller is said to have won two BAFTAs in 2024, without
  a source; she was nominated. They are fixed on Wikidata, and the next sync carries the fix.
- Two names side by side still both match; only a name inside another is dropped. A short
  name that really is meant next to a longer one starting with it ("Francis Ford Francis
  Ford Coppola") would lose the short one: not seen in headlines.
- The new known-for and awards reach actors through the next sync; the matching change
  applies to stories matched from then on.
