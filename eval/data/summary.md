# Phase 0 results

36 cases. Gold: labels by claude-opus-5-5 under policy v1.

## Clear cases (headline)

| Method | Links | Subject precision | Subject recall | Non-subjects filtered | Namesakes caught | Role accuracy | Category | Evidence verbatim |
|---|---|---|---|---|---|---|---|---|
| name-only (today) | 39 | 62% | 100% | 0% | 0% of 1 | 62% | - | - |
| headline heuristic | 39 | 81% | 71% | 73% | 0% of 1 | 69% | - | - |
| rules (ADR-0039) | 39 | 81% | 71% | 73% | 0% of 1 | 69% | - | - |

## All cases, borderline included

| Method | Links | Subject precision | Subject recall | Non-subjects filtered | Namesakes caught | Role accuracy | Category | Evidence verbatim |
|---|---|---|---|---|---|---|---|---|
| name-only (today) | 55 | 60% | 100% | 0% | 0% of 2 | 60% | - | - |
| headline heuristic | 55 | 79% | 67% | 73% | 0% of 2 | 67% | - | - |
| rules (ADR-0039) | 55 | 81% | 67% | 77% | 50% of 2 | 69% | - | - |

Noise: with 55 links, a rate near 60% has a 95% interval of about +/-13 points.
