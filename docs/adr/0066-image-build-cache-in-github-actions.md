# ADR-0066: End-to-end images built with a layer cache in GitHub Actions, never published

- **Status:** Accepted
- **Date:** 2026-10-10
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0062](0062-ci-pulls-images-from-github-registry.md) (base images from the GitHub registry), [ADR-0034](0034-docker-compose-kraft-java21.md) (Docker Compose and the Dockerfile), [ADR-0040](0040-end-to-end-checks-in-github-actions.md) (end-to-end checks)

## Context

ADR-0062 takes Docker Hub out of CI's image pulls. Building Newsreel's own three images is
still slow. Each end-to-end run:
- starts from an empty Docker cache, then copies all the sources;
- downloads every Maven dependency again (about 335 MB) before packaging. The Dockerfile's
  `--mount=type=cache` only helps on a machine that keeps its cache, which a runner never does.

The obvious next step is building the images once in CI and publishing them to the GitHub
registry, then having end-to-end runs pull them. It doesn't fit:
- **Public packages** would let anyone pull and decompile the code, and the repository is
  kept private.
- **Private packages** get 500 MB free. Three images per commit would pass that within days,
  then cost money and need clean-up rules.

GitHub Actions' cache, by contrast, is private to the repository and free up to 10 GB, and
BuildKit can keep image layers in it (`type=gha`).

## Decision

- **The Dockerfile downloads dependencies in a layer of their own.** It copies the POMs
  first and runs `mvn dependency:go-offline`, excluding our own `com.newsreel` modules,
  which aren't downloadable. Only then does it copy the sources and package. That layer is
  reused until a POM changes. The cache mount is gone: it would hide the layer's repository.
- **The image build packages only the deployed modules** (`-pl stream-processor,kafka-producer,read-api -am`).
  `eval` is never in an image.
- **The end-to-end job builds with Buildx and Bake from the Compose file,** with
  `cache-from` and `cache-to` set to `type=gha` (`mode=max`, one scope). It uses Docker's
  official actions, pinned by SHA: `docker/setup-buildx-action` and `docker/bake-action`.
  A failed build is tried once more.
- **Nothing is published.** The images exist only on the runner, as before. Build records
  aren't uploaded as artifacts, since artifacts share the 500 MB quota.

## Consequences

### Positive

- **A code change rebuilds only the jars:** no Maven downloads, no base images (cached
  layers). A POM change re-downloads the dependencies once, then they're cached again.
- Fewer requests to Maven Central and to the registry per run.
- Private and free: GitHub Actions' cache, nothing published, no credentials.

### Negative

- **A new module needs a line in the Dockerfile** (`COPY <module>/pom.xml`); without it, the
  POM-only reactor fails to build. The Dockerfile's comment says so.
- **The cache holds a few hundred MB.** GitHub evicts the least recently used entries beyond
  10 GB or after 7 days unused. An evicted cache means one slower build, not a failure.
- **Two more third-party actions** (Docker's own), pinned and kept current by Dependabot.

### Neutral

- Local builds (`docker compose build`) get the same dependency layer, in the local cache.

## Alternatives considered

- **Publish Newsreel's images to the GitHub registry:** rejected above (code exposure, or
  storage cost).
- **Build the jars on the runner and copy them into the images:** fast, but the Dockerfile
  would no longer build on its own, from a clean checkout.
- **Save the images as workflow artifacts:** they count against the 500 MB quota.

## Verification

- **The dependency step, run with plain Maven** on a copy holding only the POMs and an empty
  local repository (2026-10-10): `dependency:go-offline -DexcludeGroupIds=com.newsreel`
  succeeded and fetched 335 MB.
- **The packaging step, run offline** (`-o`) against that repository on the real sources
  built all three deployed modules, with every runtime library (49, 22 and 96 jars). So the
  cached layer holds everything they need. `eval`, which needs a few more, is no longer built.
- **`actionlint`** passes the workflow.
- **Not verified locally** (no Docker on the owner's laptop): the image build itself and the
  cache. The first end-to-end run fills the cache; the next shows the cached layers in the
  build summary.
