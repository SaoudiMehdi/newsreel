#!/usr/bin/env bash
# Daily backup of the Cassandra tables that can't be rebuilt (ADR-0049): news,
# news_by_actor and news_by_day (ADR-0051). Actors come back from Wikidata
# (IndexSync --full), but news older than NewsTopic's retention exists only in Cassandra.
#
# Runs in the cassandra image, for its cqlsh:
#   cassandra-backup.sh          wait for BACKUP_TIMEUTC every day, then back up
#   cassandra-backup.sh now      back up once and exit
#   cassandra-backup.sh restore <archive>   load an archive back (idempotent upserts)
#
# Each backup is one newsreel-<UTC time>.tar.gz in BACKUP_DIR, holding one CSV per table;
# archives older than BACKUP_KEEP_DAYS are deleted. Copy BACKUP_DIR off the host to survive
# a lost disk.
#
# A failed backup touches BACKUP_DIR/.last-failure. In daily mode the script also serves
# Prometheus metrics on :9404/metrics (ADR-0053), read from BACKUP_DIR itself at each
# scrape, so manual `now` runs count too and a restart forgets nothing:
#   backup_last_success_seconds   the newest archive's time, 0 if none
#   backup_last_failure_seconds   .last-failure's time, 0 if none
#   backup_last_size_bytes        the newest archive's size
#   backup_archives               archives kept
#   backup_process_start_seconds  when daily mode started
set -euo pipefail

HOST=${CASSANDRA_HOST:-cassandra}
KS=${CASSANDRA_KEYSPACE:-newsreel}
DIR=${BACKUP_DIR:-/backups}
KEEP=${BACKUP_KEEP_DAYS:-14}
AT=${BACKUP_TIMEUTC:-03:00}
TABLES=(news news_by_actor news_by_day)
METRICS_PORT=9404

cql() { cqlsh "$HOST" --request-timeout=300 -e "$1"; }

backup_once() {
  local stamp tmp archive
  stamp=$(date -u +%Y-%m-%dT%H%M%SZ)
  tmp="$DIR/.newsreel-$stamp"
  archive="$DIR/newsreel-$stamp.tar.gz"
  rm -rf "$DIR"/.newsreel-* "$DIR"/newsreel-*.tar.gz.part   # leftovers of a failed run
  mkdir -p "$tmp"
  for t in "${TABLES[@]}"; do
    cql "COPY $KS.$t TO '$tmp/$t.csv' WITH HEADER = TRUE" > /dev/null
  done
  # Written to a temporary name, then renamed: a half-written archive is never left behind.
  tar -czf "$archive.part" -C "$tmp" .
  mv "$archive.part" "$archive"
  echo "Backup written: $archive ($(for t in "${TABLES[@]}"; do printf '%s %s rows; ' "$t" \
    "$(($(tar -xzOf "$archive" "./$t.csv" | wc -l) - 1))"; done))"
}

# After a backup succeeded: remove its working files and the archives past retention. A
# failure here is only a warning: the backup exists, so it mustn't count as a failed one.
tidy() {
  rm -rf "$DIR"/.newsreel-*
  find "$DIR" -maxdepth 1 -name 'newsreel-*.tar.gz' -mtime +"$KEEP" -delete
}

# Serves the metrics above, computed from DIR at each scrape. Uses the image's python3,
# which cqlsh needs anyway.
serve_metrics() {
  python3 - "$DIR" "$METRICS_PORT" <<'PY'
import glob, os, sys, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DIR, PORT, STARTED = sys.argv[1], int(sys.argv[2]), time.time()

def stat(path):
    try:
        return os.stat(path)
    except OSError:
        return None

def metrics():
    archives = [s for s in map(stat, glob.glob(os.path.join(DIR, "newsreel-*.tar.gz"))) if s]
    newest = max(archives, key=lambda s: s.st_mtime, default=None)
    failure = stat(os.path.join(DIR, ".last-failure"))
    values = [
        ("backup_last_success_seconds", "Time of the newest backup archive, 0 if none", newest.st_mtime if newest else 0),
        ("backup_last_failure_seconds", "Time of the last failed backup, 0 if none", failure.st_mtime if failure else 0),
        ("backup_last_size_bytes", "Size of the newest backup archive", newest.st_size if newest else 0),
        ("backup_archives", "Backup archives kept", len(archives)),
        ("backup_process_start_seconds", "When the daily backup loop started", STARTED),
    ]
    return "".join(f"# HELP {n} {h}\n# TYPE {n} gauge\n{n} {v}\n" for n, h, v in values)

class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != "/metrics":
            self.send_error(404)
            return
        body = metrics().encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass  # one line per scrape would drown the backup log

ThreadingHTTPServer(("", PORT), Handler).serve_forever()
PY
}

restore() {
  local archive=$1 tmp
  tmp=$(mktemp -d)
  trap "rm -rf '$tmp'" EXIT   # also when a COPY fails
  tar -xzf "$archive" -C "$tmp"
  for t in "${TABLES[@]}"; do
    cql "COPY $KS.$t FROM '$tmp/$t.csv' WITH HEADER = TRUE" > /dev/null
  done
  rm -rf "$tmp"
  echo "Restored: $archive"
}

case "${1:-}" in
  now)
    # On any failure (set -e exits), leave a marker for the metrics and the alert.
    trap 'touch "$DIR/.last-failure"; echo "Backup FAILED at $(date -u +%FT%TZ)" >&2' EXIT
    backup_once
    trap - EXIT   # the archive is in place: the backup succeeded
    tidy || echo "Cleaning up after the backup failed; the backup itself succeeded" >&2 ;;
  restore) restore "${2:?usage: cassandra-backup.sh restore <archive>}" ;;
  "")
    echo "Backing up ${TABLES[*]} daily at $AT UTC into $DIR, keeping $KEEP days"
    serve_metrics &
    while true; do
      now=$(date -u +%s)
      next=$(date -u -d "today $AT" +%s)
      (( next > now )) || next=$(date -u -d "tomorrow $AT" +%s)
      sleep $(( next - now ))
      # A separate process: set -e is ignored in a function called on the left of ||, so
      # calling backup_once here would carry on past a failed COPY and archive a partial backup.
      bash "$0" now || true
    done ;;
  *) echo "usage: cassandra-backup.sh [now | restore <archive>]" >&2; exit 2 ;;
esac
