# ADR-0039: Label each matched actor's role with free rules

- **Status:** Accepted
- **Date:** 2026-09-30
- **Deciders:** Mehdi SAOUDI
- **Related:** [ADR-0036](0036-feedpoller-and-newsmatcher.md) (the matcher this extends), [ADR-0038](0038-llm-article-enrichment.md) (the paid alternative, kept as an option), [ADR-0032](0032-wikidata-actor-index.md) (where sitelinks come from)

## Context

`NewsMatcher` ([ADR-0036](0036-feedpoller-and-newsmatcher.md)) files an article under
every actor whose full name appears in its title or summary. ADR-0038 proposed a Claude
call per matched article to tell apart articles *about* an actor from those that only
*mention* them, and to reject namesakes.

Its phase-0 test was built first:
- **Test set:** 36 real matched articles from the 7 feeds, with 55 article–actor links.
- **Labels:** subject / mentioned / not this person, under a written labelling policy.
- **Tooling:** in the new offline `eval` module.

The free methods were measured before any paid call:

| Method | Precision on "about this actor" | Namesakes caught |
|---|---|---|
| Name-only (what `NewsMatcher` did) | 60% | 0 of 2 |
| "Name in the headline" | 79% | 0 of 2 |

Two facts decided this ADR:

- **The owner doesn't want a running API cost.** A Claude step in the pipeline needs an
  API key and a monthly bill (about $15–100 depending on the model). A Claude subscription
  doesn't cover an automated service.
- **Most of the gain is free.** The headline alone removes most false "subjects", and
  the actor index already carries each actor's Wikipedia sitelink count, which ranks
  namesakes.

## Decision

**`NewsMatcher` labels every stored actor link as `subject` or `mentioned` using two
rules in a new `RoleClassifier`, and stores the label in `news_by_actor.role`. No API,
no key, no cost.**

1. **Headline rule:** an actor named in the article's title is its `subject`; one named
   only in the summary is `mentioned`. The title and summary are already matched
   separately, so this costs one extra set lookup.
2. **Namesake rule:** when several matched actors share the exact same indexed name, only
   the one with the most Wikipedia sitelinks is stored. Ties go to the lower IMDb id, so
   results are stable. The others aren't written: at most one of them is the person in the
   article, and the better-known one is by far the likelier. `NameIndex` now keeps each
   actor's sitelinks; `ActorIndexLoader` fills them from `ActorTopic`.

**Mentions are kept, not dropped.** A `mentioned` row is still written, so nothing a reader
might want is lost; a reader orders or filters by `role`. Only losing namesakes are
skipped, and the matcher logs them.

**Deliberately not added:**
- Rules that would only fit the 36 test articles, such as "a headline with a comma list
  is a roundup". They'd score well on this set and generalise badly.
- Any change to single-word names, which are still skipped.

## Consequences

### Positive

- **Measured gain at zero cost:** precision on "about this actor" rises from 60% to 81%
  (all 55 links), and the Tom Holland (born 1943 vs born 1996) case is resolved. It's the
  same code path as production: the eval runs `NameIndex` and `RoleClassifier` themselves.
- Actor pages can show the stories about the actor first, and mentions after.
- ADR-0038 stays possible later: the eval module, labels and runner are ready. They would
  measure Claude against *these* rules, which are the bar it now has to beat.

### Negative

- **A subject named only in the summary is labelled `mentioned`.** About 30% of true
  subjects are named only there; Collider, for example, often keeps names out of its
  headlines. Their rows are still stored, just ranked lower.
- **A namesake is caught only when both people are in the index.** "Chris Miller"
  matched the Shrek animator, and the Lord & Miller director isn't indexed, so there was
  nothing to compare against.
- **The measurement is small and in-sample.** 55 links give about ±13 points of noise, and
  the labels were drafted by a Claude model under a written policy rather than by
  independent annotators. The rules were chosen before looking at their score and have no
  tuned thresholds, which limits overfitting. Re-running the eval on newly collected
  articles is the held-out check.
- **Existing rows have no `role`.** Rows written before this ADR have `role` null, which
  a reader treats as unknown. Resetting the `imdb-news-matcher` consumer group rewrites
  them with a role (ADR-0002 replay).

### Neutral

- `news_by_actor` gains a `role text` column. `TableCreator` adds it to existing tables,
  as it did for the actor-index columns.
- The classifier only sees names; it can't read meaning. Categories, summaries and
  sentiment remain ADR-0038's, if its cost is ever accepted.

## Alternatives considered

- **ADR-0038's Claude call.** It's more capable, but it has a running cost the owner
  declined. It stays Proposed, with its test harness ready.
- **Run Claude through the owner's subscription** (Claude Code's scripted mode). That's
  fine for a one-off test but not for an automated service, so it isn't a production path.
- **A local NLP model** (NER or embeddings). It's free per call but needs RAM and CPU the
  owner's laptop doesn't have to spare, and "who is named" is already solved; "who is
  it about" is the hard part.
- **Headline rule only.** It's the same precision on clear cases, but it keeps both
  namesakes. The sitelinks rule is a few lines for a real error class.

## Verification

- `RoleClassifierTest`: headline vs summary, a name in both, the namesake kept by
  sitelinks, the tie-break, stored values.
- `mvn clean install` passes with all tests.
- The eval's report (`EnrichmentEval --report`) shows the "rules (ADR-0039)" row above,
  computed from the production classes.
- Not yet run end-to-end with Kafka and Cassandra (no Docker on the owner's laptop), same
  as ADR-0036.
