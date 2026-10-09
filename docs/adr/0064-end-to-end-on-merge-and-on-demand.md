# ADR-0064: End-to-end checks run on merge, weekly and on demand, not on every PR

- **Status:** Accepted
- **Date:** 2026-10-09
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0040](0040-end-to-end-checks-in-github-actions.md) (end-to-end checks in GitHub Actions), [ADR-0062](0062-ci-pulls-images-from-github-registry.md) (images from the GitHub registry)

## Context

ADR-0040 runs the end-to-end job on every PR that touches code, again on the merge to
`develop`, and every Monday. Each run:
- starts the whole stack (Kafka, Cassandra, the services, monitoring);
- takes 15–25 minutes;
- pulls about 1.2 GB of images.

Most PRs are small read-API or docs changes, which the `CI` workflow's build and unit tests
already cover. The duplicate runs helped exhaust Docker Hub's pull limit on 2026-10-09,
blocking every PR.

## Decision

- **PRs run it only when labelled `e2e`.** Adding the label starts it, and later pushes to a
  labelled PR run it again. Use it for big changes: the pipeline, Kafka, the Cassandra
  schema, Docker, monitoring.
- **Unchanged:** every merge to `develop` that touches code, the Monday run, and manual runs
  (Actions → End-to-end → Run workflow, on any branch).
- **Other labels don't interfere.** A PR getting another label starts a run that is skipped,
  in a concurrency group of its own, so it can't cancel a run in progress.

## Consequences

### Positive

- Far fewer runs and image pulls; PRs get their checks in minutes.
- The full stack is still checked on every merge and every week.

### Negative

- **A break that only the full stack shows is found after merging,** on `develop`, unless
  the PR was labelled. It's then fixed by a follow-up PR or a revert.
- **Choosing to label is a judgement call:** an unlabelled PR that should have been checked
  only shows up on `develop`.

### Neutral

- On an unlabelled PR, the check shows as skipped. No check is required on this private
  repository's Free plan, so nothing blocks merging.

## Alternatives considered

- **Keep it on every PR**: the most safety, at the cost that brought this ADR.
- **Manual runs only**: no surprise on `develop`, but nothing would check merges or notice
  QLever or feed changes.
- **Path filters only** (e.g. not for read-API changes): the read API is part of what the
  job checks, so most PRs would still match.

## Verification

- `actionlint` passes the workflow, including the `if:` and concurrency expressions.
- Live check on the next PRs: unlabelled shows "skipped"; adding `e2e` starts a run; adding
  another label to a labelled PR leaves a running check alone.
