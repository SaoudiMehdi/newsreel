# ADR-0001: Record architecture decisions

- **Status:** Accepted
- **Date:** 2026-09-27
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** all subsequent ADRs

## Context

This pipeline carries a number of decisions whose rationale is invisible in the code and
easy to mistake for carelessness:

- Spark is pinned at **1.6.2 with Scala 2.10** while the producer uses a **3.7.0** Kafka
  client — two incompatible generations against one broker.
- Every Cassandra column is `text`, including ratings, dates and rankings.
- Cassandra writes go through `rdd.collect()` on the driver instead of `foreachPartition`.
- Actor data is cached in CSV files **committed to the repository**.
- There is no batch layer, despite the domain being an obvious Lambda candidate.

Each of those is a defensible trade under the constraints that produced it. None of them
looks defensible from the code alone. A reviewer's first reaction to
`rdd.collect()` is "this is wrong at scale" — which is true, and is also not the point,
because the alternative required serialising a Cassandra `Session` to executors and the
decision was taken deliberately.

Without a record, three things happen: the reasoning is re-derived badly, the trade is
"fixed" without understanding what it bought, or the opposite — the trade is treated as
permanent because nobody knows it was ever a choice.

## Decision

Record every architecturally significant decision as a Markdown ADR in `docs/adr/`,
numbered sequentially, in a lightly adapted [MADR](https://adr.github.io/madr/) format:
Context → Decision → Consequences → Alternatives → Verification.

ADRs are **append-only**. A superseded record keeps its text and gains a
`Superseded by ADR-NNNN` status. `docs/adr/README.md` is the index;
`docs/adr/0000-template.md` is the template.

Records 0001–0017 are written retrospectively for decisions already in the code. Each
states explicitly where its reasoning is reconstructed rather than contemporaneous.

## Consequences

### Positive

- The "why" survives contact with a new reader — including me in six months.
- Known-bad-but-deliberate choices are documented as *deliberate*, with the conditions
  that would change them. That converts an apparent defect into tracked debt.
- Reviewers can disagree with a decision instead of with an unexplained line of code.
- Superseding records make the modernisation path explicit rather than a wish-list.

### Negative

- Ongoing maintenance cost. An ADR set that drifts from the code is worse than none,
  because it is trusted.
- Retrospective records risk post-hoc rationalisation — describing the decision as more
  considered than it was. Mitigated by labelling them, not eliminated.
- Temptation to over-document. Routine choices do not need records.

### Neutral

- Numbers are permanent and never reused, so gaps appear if a record is withdrawn.
- ADRs describe decisions, not designs. The system-wide picture lives in
  `docs/architecture.md` and links out.

## Alternatives considered

### Keep the reasoning in the README

Tried first — the README's "Architectural Improvements" section held the roadmap. It
conflates *what the system is* with *what we wish it were*, has no notion of status, and
loses the alternatives that were rejected. A reader cannot tell which parts are built.

### Comments in the code

Right place for *how*, wrong place for *why not*. A comment cannot hold "we rejected the
Spark Cassandra connector because…" without dwarfing the code, and it disappears when the
code is refactored.

### A wiki or issue tracker

Not versioned with the code, so it cannot be reviewed in the same pull request as the
change it justifies, and it rots invisibly.

## Verification

`docs/adr/README.md` index is complete and every linked file exists.

## Notes

- Michael Nygard, [Documenting architecture decisions](https://cognitect.com/blog/2011/11/15/documenting-architecture-decisions)
- [MADR](https://adr.github.io/madr/)