# ADR-0049: Back up the news tables daily, and test the restore in CI

- **Status:** Accepted
- **Date:** 2026-10-07
- **Deciders:** Mehdi SAOUDI
- **Related:** [ADR-0003](0003-kafka-as-ingestion-buffer.md) (Kafka keeps what was fetched), [ADR-0032](0032-wikidata-actor-index.md) (the index is rebuildable), [ADR-0040](0040-end-to-end-checks-in-github-actions.md) (where the restore is tested)

## Context

Cassandra runs as a single node with RF=1, so losing its disk loses its data. Most of
that data can be rebuilt:

| Data | Rebuilt from |
|---|---|
| `actors`, `actors_by_birthday` | Wikidata: `IndexSync --full` |
| `news`, `news_by_actor`, for articles still in `NewsTopic` | Replaying `NewsTopic` (resetting `NewsMatcher`'s group) |
| `news`, `news_by_actor`, for older articles | **Nothing.** Feeds only show their latest items, and `NewsTopic` keeps a week (the broker default) |

The news history is the product's memory ("what was said about this actor"), and the
only data that can't be fetched again. Nothing backed it up.

## Decision

- **A `cassandra-backup` service** in Compose, running `ops/cassandra-backup.sh` in the
  `cassandra:4.1` image for its `cqlsh`. The script replaces the image's entrypoint, so no
  second Cassandra starts.
- **Once a day** (`BACKUP_TIMEUTC`, default 03:00), it exports `news` and `news_by_actor`
  with `cqlsh COPY TO` into one `newsreel-<UTC time>.tar.gz` under `BACKUP_DIR` (default
  `./backups`). Archives older than `BACKUP_KEEP_DAYS` (default 14) are deleted.
- **The archive is written atomically**: to a temporary name, then renamed, so a failed
  run never leaves a half archive.
- **Restoring** is the same script: `restore <archive>` loads the CSVs back with
  `COPY FROM`. Rows are upserts on their primary keys, so restoring over live data is
  safe.
- **The restore is tested in CI** (end-to-end stage 12):
  1. take a backup;
  2. empty both tables;
  3. restore;
  4. check that every backed-up article is back, by count and by a sampled article id.

  A backup that has never been restored isn't known to work.

## Consequences

### Positive

- The one irreplaceable dataset has a daily copy, and the copy is **proven restorable**
  on every end-to-end run.
- Plain CSV in a tarball: readable with any tool, independent of Cassandra's version or
  on-disk format.
- No new image or dependency: the backup runs `cqlsh` from the Cassandra image already
  used.

### Negative

- **The backups live on the same host** until something copies `./backups` elsewhere. A
  lost disk loses both. Copying off-host (e.g. `rclone` to object storage) belongs to the
  deployment, once a host is chosen.
- `COPY TO` reads whole tables, so it isn't meant for hundreds of millions of rows. At a
  few dozen matched articles a day, it takes seconds for years of history. Beyond that,
  `nodetool snapshot` (SSTable-level) is the next step.
- A backup failure is logged, not alerted on: the backup container exposes no metrics.

### Neutral

- Up to a day of news can be lost (the time since the last backup). Those articles are
  usually still in `NewsTopic` and can be replayed.

## Alternatives considered

- **`nodetool snapshot`:** consistent and fast, but it produces SSTables tied to the
  Cassandra version, needs file-level access to the node's data directory, and its
  restore is more involved. Overkill at this size.
- **Keep `NewsTopic` forever, and treat it as the backup:** Kafka sits on the same disk,
  so this protects against a lost table, not a lost host. It's also a heavier change to
  retention.
- **Cassandra replication (RF ≥ 3):** availability, not backup. A bad write or a
  `TRUNCATE` replicates too.

## Verification

- The script's backup, restore, pruning and leftover cleanup were run locally against a
  fake `cqlsh`.
- End-to-end stage 12 takes a real backup, empties `news` and `news_by_actor`, restores,
  and checks every backed-up article is back.
