# ADR-0062: CI pulls Docker Hub images from the repository's GitHub registry

- **Status:** Accepted
- **Date:** 2026-10-09
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0040](0040-end-to-end-checks-in-github-actions.md) (end-to-end checks in GitHub Actions), [ADR-0045](0045-metrics-and-alerting.md) (the monitoring images)

## Context

From 2026-10-09, CI started failing on Docker Hub, not on the code:
- **`monitoring-config` and every end-to-end run** failed with `429 Too Many Requests` /
  "unauthenticated pull rate limit". Docker Hub caps anonymous pulls per IP, and GitHub's
  runners share IPs, so other projects' traffic used up our quota.
- **Re-runs failed the same way.**

Each partial fix taught something:

| Tried | Result |
|---|---|
| `mirror.gcr.io` (Google's Docker Hub mirror) | It caches only popular images. `prom/prometheus` and `cassandra:5.0` still came from Docker Hub, and its fallback dropped the login's credentials |
| Prometheus and Alertmanager from `quay.io` | **Fixed `monitoring-config`**. Those images are published there by their project |
| A Docker Hub login (repository secrets) | It worked once. Then Docker Hub's sign-in answered `500`, and the account itself hit `429` after several retried runs, while Docker's status page showed everything operational |

The end-to-end job pulls six Docker Hub images: `maven` and `eclipse-temurin` (build
bases), BuildKit's `docker/dockerfile` frontend, `cassandra`, `apache/kafka` and
`grafana/grafana`. All but the last three exist only on Docker Hub.

GitHub Actions reads its own repository's GitHub Container Registry (`ghcr.io`) with the
built-in `GITHUB_TOKEN`, with no rate limit.

## Decision

- **A `mirror-images` workflow copies the six images** to
  `ghcr.io/<owner>/newsreel-mirror/<image>` with `docker buildx imagetools create`. That
  copies the whole manifest list, every architecture. It runs on demand, every Monday, and
  when `develop`'s `Dockerfile` or `docker-compose.yml` changes, so a merged Dependabot
  bump is copied right away. It reads Docker Hub logged in when the secrets exist, retries,
  and pulls each image once a week at most.
- **Copies go into public packages, in two passes.** New packages start private, and private
  storage is capped at 500 MB free, below the copies' size. So the workflow first creates
  each missing package with a placeholder of a few KB. Once you've made it public in its
  settings, the next run copies the real image into it.
- **"Public" is checked as an outsider would,** never through GitHub's packages REST API,
  which doesn't accept the workflow's token. An anonymous client must get a pull token and
  the placeholder's manifest from `ghcr.io`. A private or missing package is refused, and so
  is any error, so nothing is ever copied into a private package (and billed). Such packages
  are skipped, with a warning saying what to do.
- **The list is derived, not maintained.** `.github/mirror/images.sh` reads the Dockerfile's
  `# syntax=` and `FROM` lines and Compose's `image:` lines. It leaves out other registries
  (quay.io), locally built images (`newsreel/*`) and stage names.
- **The end-to-end job uses the copies.** It logs in to `ghcr.io` with `GITHUB_TOKEN`
  (`packages: read`). Then, **in its own checkout only**, it points each image that has a
  copy at the copy, matching names literally. An image without a copy yet still comes from
  Docker Hub, so a bump merged before the mirror has run can't fail the job.
- **The repository's files don't change.** Compose and the Dockerfile keep their Docker Hub
  names, so local `docker compose up` and Dependabot work as before.
- **The Docker Hub token is only given to `mirror-images`** (least privilege). The
  end-to-end job no longer logs in to Docker Hub: an image without a copy yet is pulled
  anonymously.
- **Kept from the earlier attempts:** Prometheus and Alertmanager from quay.io, and retries
  around pulling.

## Consequences

### Positive

- End-to-end runs no longer depend on Docker Hub's limits or availability for the images
  they need, once copied.
- No credentials to manage for CI's pulls: `GITHUB_TOKEN` is built in.
- Local development and Dependabot are unchanged.

### Negative

- **CI runs the copies, not Docker Hub directly.** A tag republished on Docker Hub (a
  patched JRE) reaches CI at the next weekly copy, or on demand.
- **The copies need one successful run** of `mirror-images`, which itself reads Docker Hub
  (six images, once). Until then, and for an image just bumped, the job falls back to
  Docker Hub.
- **The copies are public packages.** They take about 1.2 GB for linux/amd64 alone (more
  than 4 GB with every architecture), over the 500 MB that private packages get free. Public
  packages are free and unlimited. They are only copies of public Docker Hub images: the code
  and the repository stay private, and others can only see that `newsreel-mirror/...`
  packages exist. GitHub doesn't let a container package go back to private once public;
  undoing it means deleting the packages.

### Neutral

- **The visibility is set by hand, once:** GitHub has no API to make a user's package
  public, so each package is switched in its settings after the first copy. Until then,
  the job still reads them with `GITHUB_TOKEN`.

## Alternatives considered

- **`mirror.gcr.io`**: tried; partial coverage, and it breaks authenticated fallback.
- **Private copies**: about 1.2 GB, over the free 500 MB, so a payment method and a small
  monthly cost.
- **A paid Docker Hub plan**: removes the limit, for a monthly cost and an account to keep.
- **Caching image tarballs in the Actions cache**: a cache miss still pulls from Docker Hub,
  and multi-GB caches evict each other.
- **Rewriting the repository's Compose file and Dockerfile to `ghcr.io` names**: it would
  break local runs without a GitHub login, and Dependabot's updates.

## Verification

- **`images.sh`** lists exactly the six images, and leaves out the quay.io images,
  `newsreel/*` and stage names.
- **The rewrite step,** run locally on copies of the real files with one copy faked missing:
  every other reference points at its copy (the syntax line, both `FROM` lines, both Kafka
  services, Grafana), the missing one stays on Docker Hub, and nothing else changes.
- **The public check** (`is_public`, run locally as written in the workflow, 2026-10-11): our
  not-yet-created package, an empty name and a scope-injection attempt (`…:pull,push`) are
  refused, and so is a public image without a `placeholder` tag. The same function, asking
  for an existing tag, accepts a public image (`actions/actions-runner:latest`).
- **`actionlint`** passes all three workflows.
- **Not verified locally:** the copy itself and the pulls from `ghcr.io`, which need GitHub
  Actions. The first `mirror-images` run, on merge, shows the copies; the next end-to-end
  run shows them used ("Using ghcr.io/…").
