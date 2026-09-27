# ADR-0015: Extract tags by stopword-filtered word frequency

- **Status:** Accepted
- **Date:** 2026-09-27 (retrospective — decision made during initial development)
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0009](0009-at-least-once-with-idempotent-upserts.md), [ADR-0008](0008-cassandra-query-first-data-model.md)

## Context

News articles arrive as unstructured prose. The serving layer needs something queryable to
represent what an article is *about* — for grouping related articles, surfacing trending
topics, and giving `newsTable` a dimension beyond the raw body.

This is the one genuinely *computational* step in the pipeline. Everything else is
reshape-and-store; this derives new information. It is also the reason the processing layer
is a stream engine rather than a plain consumer
([ADR-0006](0006-spark-streaming-dstream-api.md)) — enrichment is where per-record CPU work
lives and where it is expected to grow.

The options span a wide cost range:

| Approach | Needs | Quality |
|---|---|---|
| Word frequency + stopwords | Nothing | Crude |
| TF-IDF | Corpus-wide document frequencies | Good |
| Named-entity recognition | An NLP library and models | Best for this domain |
| Embeddings / topic models | Model hosting, training | Overkill |

Two constraints narrowed it sharply. **TF-IDF needs corpus statistics** — document
frequencies across all articles — which in a streaming context means either maintaining
mutable global state in Spark or a two-pass design; Spark 1.6 DStreams make stateful
aggregation awkward (`updateStateByKey` with checkpointing) and the checkpoint setup is
already unreliable ([ADR-0007](0007-kafka-direct-stream.md)). **NLP libraries mean a real
dependency** — Stanford CoreNLP or OpenNLP plus models, on a Scala 2.10 / Java 8 classpath
alongside Spark 1.6, where dependency convergence is already delicate.

There is also a constraint from [ADR-0009](0009-at-least-once-with-idempotent-upserts.md):
the transformation must be **deterministic**, because replays recompute it. Anything
depending on mutable corpus state produces different output on replay for the same input.

## Decision

Compute tags as the **top 10 most frequent words in the article body, after stopword
removal**, stored as a comma-separated `text` column.

```java
private String processBody(String body) {
    Map<String, Integer> freq = new HashMap<>();
    Stream.of(body.toLowerCase().split("[^a-zA-Z]"))
          .filter(w -> w.length() > 2 && !stopwords.contains(w))
          .forEach(w -> freq.merge(w, 1, Integer::sum));

    return freq.entrySet().stream()
            .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
            .limit(TOP_WORDS)      // 10
            .map(Map.Entry::getKey)
            .collect(Collectors.joining(", "));
}
```

Pipeline: lowercase → split on non-alphabetic characters → drop words of ≤2 characters →
drop stopwords (429 lines in `src/main/resources/stopwords.txt`) → count → sort descending →
take 10 → join. Result is written to `newsTable.common_words`.

## Consequences

### Positive

- **Zero dependencies.** Pure JDK streams. Nothing added to a classpath where Spark 1.6 and
  Scala 2.10 already constrain every version choice.
- **Purely per-record and stateless**, so it is deterministic *given a fixed stopword list* —
  which is what [ADR-0009](0009-at-least-once-with-idempotent-upserts.md) requires, and what
  makes it safely parallelisable across partitions once
  [ADR-0010](0010-driver-side-cassandra-writes.md) is fixed.
- **Cheap.** Single pass plus a sort of the distinct-word map, on bodies of a few kilobytes.
- **Debuggable and explainable.** The output can be verified by eye against the article; no
  model, no opaque scoring.
- Works acceptably in practice, because entertainment news repeats the subject's name and the
  film title — the very terms that make useful tags.

### Negative

- **Tags are not actually reproducible across a stopword-list change.** The determinism above
  holds only for a fixed list. Editing `stopwords.txt` — or changing `TOP_WORDS` — means a
  replay produces *different* `common_words` than the original run. The row stays internally
  consistent, so this does not break idempotence, but the derived field is not reproducible
  from the source record alone. Under [ADR-0002](0002-kappa-architecture.md), where replay is
  the only reprocessing mechanism, that is a real limitation. Versioning the extraction
  (`common_words_version`) would make it auditable.
- **Frequency is a weak proxy for salience.** Without corpus-wide document frequency, words
  common to *all* entertainment news ("film", "movie", "star", "role", "actor") dominate
  every article's tags. They are frequent and non-stopwords, so they survive the filter and
  crowd out the terms that actually distinguish this article. This is the core quality
  problem, and it is exactly what TF-IDF exists to solve.
- **No stemming or lemmatisation.** "actor", "actors", "acting" count as three separate
  words, splitting the frequency of a single concept across variants and pushing all of them
  down the ranking.
- **Multi-word entities are destroyed.** `split("[^a-zA-Z]")` breaks "Tom Hanks" into "tom"
  and "hanks", and "Saving Private Ryan" into three unrelated tokens. Names and titles — the
  most valuable tags in this domain — cannot be represented. This is the strongest argument
  for NER.
- **Non-alphabetic input is lost entirely.** Digits, accented characters and hyphens are
  split points, so "Se7en" becomes "se"+"n", "Amélie" becomes "am"+"lie", and "sci-fi"
  becomes two tokens. Non-English names are mangled.
- **`stopwords.contains(w)` is a `List` scan** — O(429) per token, so roughly a thousand
  string comparisons per word of article. A `HashSet` is a one-line fix and the single
  cheapest improvement available.
- **`stopwords` is silently empty on load failure.** `Files.readAllLines` failure logs a
  warning and leaves `Collections.emptyList()`, so every article's tags become
  ("the", "and", "was"…) with no error. A missing file should fail startup.
- **Comma-joined text is not queryable.** `common_words` cannot be filtered or indexed by
  tag; finding all articles tagged "hanks" means a full scan and a substring match. A
  `set<text>` column with a secondary index — or a `news_by_tag` table — is what the data
  wants ([ADR-0008](0008-cassandra-query-first-data-model.md)).

### Neutral

- The 429-line stopword list is an English list; non-English articles are unfiltered.
- `TOP_WORDS = 10` is a hardcoded constant, not configuration.
- `processBody` runs on the driver as a consequence of
  [ADR-0010](0010-driver-side-cassandra-writes.md), so the one CPU-bound step currently gets
  no parallelism at all.

## Alternatives considered

### TF-IDF over the article corpus

The correct algorithm for this problem — it directly solves the "film/movie/star dominate
everything" failure. Rejected on the streaming constraint: it needs corpus-wide document
frequencies, meaning mutable global state in Spark 1.6 DStreams (`updateStateByKey` over
unreliable checkpoints) or a two-pass design, and it makes the transformation
non-deterministic across replays. **Becomes tractable with
[ADR-0018](0018-migrate-to-structured-streaming.md)**, where stateful aggregation is
first-class — and the cleanest form is a periodic batch job maintaining a document-frequency
table that the stream reads.

### Named-entity recognition (Stanford CoreNLP, OpenNLP)

The best fit for the domain: it would extract "Tom Hanks" and "Saving Private Ryan" as single
entities, solving the multi-word problem that frequency counting cannot. Rejected on
dependency risk against a Spark 1.6 / Scala 2.10 classpath, model distribution size, and
per-record cost. The highest-value future upgrade.

### Spark MLlib `HashingTF` + `IDF`

Available in Spark 1.6 and idiomatic. Rejected for the same statefulness reason as TF-IDF
generally, plus hashing loses the word→tag mapping, and the output is a feature vector rather
than human-readable tags.

### Store the raw body only, extract at read time

Defers the cost and allows the algorithm to change without replay. Rejected: it pushes CPU
work into every read path, and it would leave the pipeline with no derivation step at all —
the enrichment layer would have nothing to do.

## Verification

- `NewsStreamConsumer.processBody()` and `TOP_WORDS = 10`.
- `NewsStreamConsumer.run()` — `Files.readAllLines(STOPWORDS_PATH)` with warn-and-continue.
- `spark-processor/src/main/resources/stopwords.txt` — 429 lines.
- `newsTable.common_words` declared `text` in `TableCreator`.

## Notes

**Applied 2026-09-28:** stopwords are now a `HashSet` (was a `List`, an O(n) scan per
token), and a failed load now fails startup instead of silently enriching against an
empty list.

Remaining, no ADR needed: make `TOP_WORDS` configurable; store `common_words` as
`set<text>`. The TF-IDF and NER upgrades do warrant their own records when attempted —
see [ADR-0028](0028-general-news-api-with-inline-relevance-agent.md), which supersedes
this ADR as the primary mechanism once implemented.