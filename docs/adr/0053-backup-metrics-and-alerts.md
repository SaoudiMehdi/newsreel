# ADR-0053: Expose the news backup's state as metrics, and alert on a failed or missing backup

- **Status:** Accepted
- **Date:** 2026-10-08
- **Deciders:** Mehdi SAOUDI
- **Related:** [ADR-0049](0049-daily-news-backup.md) (the daily news backup), [ADR-0045](0045-metrics-and-alerting.md) (metrics and alerting)

## Context

ADR-0049 backs up the news tables every day, because the news history is the one dataset
that can't be fetched again. It listed a gap: **a backup failure is logged, not alerted on**.
The backup container exposes no metrics, so a failing backup would go unnoticed until a
restore was needed.

Looking at the failure path also turned up a bug. The daily loop ran
`backup_once || echo "Backup FAILED"`. Bash ignores `set -e` inside a function called on
the left of `||`, so a failed `COPY` didn't stop the backup: the script archived the CSVs
it had, logged "Backup written", and counted a partial backup as a success. The
end-to-end check only ran the `now` mode, where `set -e` works, so it never saw this.

## Decision

### Failures are recorded, and never archived

- **Each daily backup runs as its own process** (`cassandra-backup.sh now`), so `set -e`
  applies: the first failing command ends the backup before anything is archived.
- **A failed backup touches `BACKUP_DIR/.last-failure`** (an `EXIT` trap in `now` mode),
  whether it ran from the daily loop or by hand.
- **The archive step stops on a `tar` failure** too: `tar` and the rename are separate
  commands, not `tar && mv`, which `set -e` doesn't stop on either.

### Metrics, read from the backups folder

In daily mode, the script also serves Prometheus metrics on `:9404/metrics`. The server is a
few lines of Python, run with the `python3` that the cassandra image already has for cqlsh.
It computes the values from `BACKUP_DIR` at each scrape, so manual runs count too, and a
restart forgets nothing:

| Metric | Value |
|---|---|
| `backup_last_success_seconds` | Time of the newest archive, 0 if none |
| `backup_last_failure_seconds` | Time of `.last-failure`, 0 if none |
| `backup_last_size_bytes` | Size of the newest archive |
| `backup_archives` | Archives kept |
| `backup_process_start_seconds` | When the daily loop started |

Prometheus scrapes it as job `backup` (port 9404, not published), and Compose uses it for the
service's health check, like the pipeline services.

### Two alerts

| Alert | Fires when | Severity |
|---|---|---|
| `BackupFailed` | The last failure is newer than the newest archive. It resolves with the next good backup | warning |
| `BackupStale` | No good backup for 26 hours (a day plus 2 hours of slack), once the loop has been running that long, so a fresh install gets its first day | critical |

A stopped backup container is already `ServiceDown`.

## Consequences

### Positive

- A failing backup is noticed the same day, and a missing one within 26 hours, through the
  usual Alertmanager route (Discord when configured).
- A partial backup can no longer pass as a good one.
- No new service and no new image.

### Negative

- **The backup container now runs a small HTTP server**, and depends on the cassandra
  image shipping `python3`. If a future image drops it, the health check and `ServiceDown`
  show it at once.
- `.last-failure` stays in `BACKUP_DIR` after a recovery. It's only compared with the newest
  archive's time, so it doesn't fire again.
- An archive copied into `BACKUP_DIR` by hand counts as a good backup, since the metrics
  read file times.

### Neutral

- Alerts need the monitoring profile, like every other alert (ADR-0045).

## Alternatives considered

- **A Pushgateway**, with the script pushing its result: another service to run, and a
  pushed value outlives the container that pushed it.
- **node_exporter's textfile collector**: another service, which would also expose the
  host's metrics, not needed here.
- **Checking the backups folder from the read API or the producer**: it would mix
  concerns, and need the folder mounted in a second service.
- **Alerting only on `BackupStale`**: simpler, but a failure would wait up to 26 hours to be
  noticed.

## Verification

- The script, with a fake `cqlsh`:
  - a good backup writes an archive and no marker;
  - a failing `COPY` exits 1, touches `.last-failure`, and leaves no archive;
  - the daily loop's call does the same;
  - the next good backup is newer than the marker, so the alert resolves.
- The previous script, run against the same failure, archived a partial backup and logged
  "Backup written". That's the bug fixed here.
- The metrics server, run with Python 3.10 (the image's version):
  - `/metrics` returns `200` with the Prometheus text format, accepted by
    `promtool check metrics`;
  - the Compose health check's request gets `200`, and any other path gets `404`.
- `promtool check config` and `promtool test rules`, with 2 new rule tests. Both are
  caught when the rule they test is broken.
- End to end:
  - stage 10: the backup target is scraped, and its metrics exist;
  - stage 11: `cassandra-backup` is healthy;
  - stage 12: a backup with Cassandra unreachable fails, leaves no archive, shows in the
    metrics and fires `BackupFailed`; the good backup that follows clears it.
