# eval: ADR-0038 phase 0

Offline tooling to measure whether the Claude enrichment step proposed in
[ADR-0038](../docs/adr/0038-llm-article-enrichment.md) beats name-only matching.
It is never deployed.

## 1. Collect cases (free, no key)

Run from the repo root a few times a day for ~3 days (feeds only show their latest
~10 items):

```bash
mvn -q -B -f eval/pom.xml exec:java -Dexec.mainClass=eval.CaseCollector
```

Each run builds the actor index from QLever, polls the same 7 feeds as `FeedPoller`,
matches with `NameIndex`, and appends every new matched article to
`.claude/hillclimb/article-enrichment/cases/live.jsonl` with its candidate actors and
their Wikidata descriptions. Articles already collected are skipped. It needs no
Kafka, Cassandra or API key, takes ~30 s and ~300 MB of RAM. The first run
(2026-09-30) produced 36 cases with 55 candidate links.

Run `mvn -q -B install -DskipTests` once first, so the module can see the pipeline's classes.

## 2. Label

Each case is labelled with, per candidate actor, `subject` / `mentioned` /
`not_this_person`, plus one category per article. The policy is on the labelling page.
Claude drafts the labels; the owner confirms or corrects every one, and only confirmed
labels are gold. Cases where two careful people could disagree are tagged
`borderline` and reported separately.

## 3. Grade

```bash
mvn -q -B -f eval/pom.xml exec:java -Dexec.mainClass=eval.EnrichmentEval -Dexec.args="--report"
```

This is free and needs no key. It compares name-only matching, the headline heuristic and
the production `RoleClassifier` ([ADR-0039](../docs/adr/0039-free-rule-based-role-classifier.md))
against the gold labels, and writes `summary.md`. On the first 36 cases, precision on
"about this actor" was 60% for name-only and 81% for the rules.

`--model claude-sonnet-5` (with `--limit 5` for a pilot) also runs ADR-0038's Claude
call. It needs `ANTHROPIC_API_KEY` and costs money, so it hasn't been run. Its results
resume if interrupted. The two solutions are compared in
[docs/news-role-comparison.md](../docs/news-role-comparison.md).

The grading is programmatic, per (case, candidate) link:

- **Subject precision, recall and specificity**, against the gold labels, for:
  - name-only matching (every match counts as subject: today's pipeline);
  - a headline heuristic (subject if named in the title), a trivial baseline;
  - Claude Opus 5;
  - Claude Sonnet 5.
- **Namesake detection:** recall of `not_this_person`.
- **Category accuracy:** exact match, also accepting the listed alternates.
- **Evidence:** the share of quotes that appear verbatim in the article.
- **Cost and latency**, from each response's `usage` and timing.
