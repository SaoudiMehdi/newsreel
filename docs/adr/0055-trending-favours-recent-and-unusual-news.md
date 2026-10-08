# ADR-0055: Score trending by recent news, relative to each actor's usual amount

- **Status:** Accepted
- **Date:** 2026-10-08
- **Deciders:** Mehdi SAOUDI
- **Related:** [ADR-0051](0051-latest-news-feed-and-trending.md) (the news feed and trending)

## Context

ADR-0051 ranks "trending" by a plain count over 7 days: 2 per article about an actor, 1
per mention. It listed two gaps:

- **No decay.** An article from 6 days ago counts as much as one from this morning.
- **No normalisation.** Actors who are always in the news always top the list, so it shows
  who is famous rather than who is trending.

## Decision

The score of an actor over the window (7 days by default) is:

```
score = Σ weight × 0.5^(age / 48 h)  /  √(1 + usual)
```

- **`weight`** is 2 for an article about the actor and 1 for a mention, as before.
- **`age`** is the article's age, so its weight halves every two days. Over 7 days, the
  oldest articles count about a tenth.
- **`usual`** is the actor's weight over the **28 days before the window**, without decay,
  scaled to the window's length (× 7/28 for 7 days).
- **The square root** dampens the normalisation, so a famous actor's real surge still
  ranks high. Dividing by `1 + usual` itself would favour any actor seen once over
  everyone else.

For example, with all articles from this morning:

| Actor | This week | Usual for a week | Score |
|---|---|---|---|
| A star's surge | 30 mentions | 10 | 30 ÷ √11 ≈ 8.8 |
| A newcomer | 4 mentions | 0 | 4 |
| A star's usual week | 10 mentions | 10 | 10 ÷ √11 ≈ 3.0 |

The usual weight is only counted for actors in the window. It costs **28 more
single-partition reads of `news_by_day`**, once per 10-minute cache (ADR-0051). Ties go
to the actor with more articles about them, then to the id, as before.

`/api/trending` keeps `about` and `mentions` as plain counts for the window. **`score` is
now a decimal**, rounded to 2 places; the page doesn't show it.

## Consequences

### Positive

- New and rising names reach the list. The usual stars appear when they have more news
  than usual.
- Yesterday's story outranks last week's.
- No schema or pipeline change: the same table, read further back.

### Negative

- **Trending needs a month of history to normalise.** On a new install, nobody has usual
  news yet, so the ranking is a decayed count until the history builds up.
- **The score is harder to explain** than a count. The page shows the counts, and its
  tooltip says how the list is ranked.
- 35 reads instead of 7 per cache refresh: still negligible at a few dozen articles a day.

### Neutral

- `score` changes from an integer to a decimal: a JSON client that assumed an integer must
  accept decimals. The page never read it.

## Alternatives considered

- **Decay only**: fixes recency, but stars keep the top places.
- **Dividing by `1 + usual`**, without the square root: anyone mentioned once outranks a
  star with three times the usual news.
- **A z-score over daily counts**: statistically cleaner, but unstable with the few
  articles a day each actor gets, and harder to explain.
- **Storing daily counts per actor** in a new table: fewer reads, but a pipeline change for
  a query that is cached and cheap already.

## Verification

- `NewsFeedServiceTest`:
  - with no usual news, the score is the decayed weight: `2 × 0.5^(2/48)` for an article
    2 hours old;
  - with equal counts, the newer article ranks first, and one 6 days old weighs
    `0.5^3` while its counts aren't decayed;
  - surge, then newcomer, then a star's usual week, with the exact scores;
  - articles before the 28-day baseline are ignored;
  - the cache and the empty feed, as before.
- `ApiControllerTest`: the trending JSON with decimal scores (1.94 and 0.97).
