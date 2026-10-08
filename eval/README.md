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
`eval/data/cases/live.jsonl` with its candidate actors and their Wikidata descriptions. Articles already collected are skipped. It needs no
Kafka, Cassandra or API key, takes ~30 s and ~300 MB of RAM. The first run
(2026-09-30) produced 36 cases with 55 candidate links.

Run `mvn -q -B install -DskipTests` once first, so the module can see the pipeline's classes.

## 2. Label

Each case is labelled with, per candidate actor, `subject` / `mentioned` /
`not_this_person`, plus one category per article, in `eval/data/cases/gold.jsonl`. Cases
where two careful people could disagree are tagged `borderline` and reported separately.

The first 36 cases were labelled by Claude Opus 5.5 under a written policy (v1); each
label records this in its `labelledBy` field. They are model labels, not independent human
judgements, so treat the figures below as indicative.

## 3. Grade

```bash
mvn -q -B -f eval/pom.xml exec:java -Dexec.mainClass=eval.EnrichmentEval -Dexec.args="--report"
```

This is free and needs no key. It compares name-only matching, the headline heuristic and
the production `RoleClassifier` ([ADR-0039](../docs/adr/0039-free-rule-based-role-classifier.md))
against the gold labels, and writes `eval/data/summary.md`. On the first 36 cases, precision on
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

## Published data

`eval/data/` holds what the figures were measured on, except the articles' text:

| File | Published | Contents |
|---|---|---|
| `cases/gold.jsonl` | Yes | The labels: per case, each candidate actor's role, the category, `borderline`, `labelledBy` |
| `cases/articles.jsonl` | Yes | Per case: the article's link, source and date, and its candidate actors (Wikidata id, name, description, dates, sitelinks) |
| `summary.md` | Yes | The results tables, as last generated |
| `cases/live.jsonl` | **No** (gitignored) | The same cases with each publisher's headline and summary |
| `runs/` | **No** (gitignored) | Model responses, which quote the articles |

The headlines and summaries belong to their publishers, so they aren't redistributed here.
The labels and links let anyone inspect what was measured. To re-run the grading, collect
and label your own cases (sections 1 and 2): without `live.jsonl`, the grader stops with an
explanation rather than writing empty results.
