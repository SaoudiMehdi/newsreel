#!/usr/bin/env bash
# Daily backup of the Cassandra tables that can't be rebuilt (ADR-0049): news,
# news_by_actor and news_by_day (ADR-0051). Actors come back from Wikidata
# (IndexSync --full), but news older than NewsTopic's retention exists only in Cassandra.
#
# Runs in the cassandra image, for its cqlsh:
#   cassandra-backup.sh          wait for BACKUP_TIMEUTC every day, then back up
#   cassandra-backup.sh now      back up once and exit
#   cassandra-backup.sh restore <archive>   load an archive back (idempotent upserts, each row
#                                           with the TTL it has left; removals re-applied)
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
#   offsite_last_success_seconds  the last off-site copy (ops/offsite-copy.sh), 0 if none
#   offsite_last_failure_seconds  the last failed off-site copy, 0 if none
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
    offsite = stat(os.path.join(DIR, ".last-offsite"))   # ops/offsite-copy.sh
    offsite_failure = stat(os.path.join(DIR, ".last-offsite-failure"))
    values = [
        ("backup_last_success_seconds", "Time of the newest backup archive, 0 if none", newest.st_mtime if newest else 0),
        ("backup_last_failure_seconds", "Time of the last failed backup, 0 if none", failure.st_mtime if failure else 0),
        ("backup_last_size_bytes", "Size of the newest backup archive", newest.st_size if newest else 0),
        ("backup_archives", "Backup archives kept", len(archives)),
        ("backup_process_start_seconds", "When the daily backup loop started", STARTED),
        ("offsite_last_success_seconds", "Time of the last off-site copy, 0 if none", offsite.st_mtime if offsite else 0),
        ("offsite_last_failure_seconds", "Time of the last failed off-site copy, 0 if none", offsite_failure.st_mtime if offsite_failure else 0),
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

# Writes each archived row back with the TTL it has left (ADR-0077: news expires two years
# after publication). COPY FROM would write rows with no TTL, so a restored archive would never
# expire. Rows already past the retention aren't restored, and the exclusions file is applied
# again (ADR-0075): a restore never brings back a story or a person that was removed.
restore() {
  local archive=$1 tmp
  tmp=$(mktemp -d)
  trap "rm -rf '$tmp'" EXIT   # also when a step fails
  tar -xzf "$archive" -C "$tmp"
  python3 - "$tmp" "$KS" "${NEWS_RETENTIONDAYS:-730}" "${EXCLUSIONS_FILE:-}" "${TABLES[@]}" > "$tmp/restore.cql" <<'PY'
import csv, os, sys
from datetime import datetime, timedelta, timezone

tmp, ks, days, exclusions_file, tables = sys.argv[1], sys.argv[2], int(sys.argv[3]), sys.argv[4], sys.argv[5:]
now, retention = datetime.now(timezone.utc), timedelta(days=days)
actors, articles, links = set(), set(), set()
if exclusions_file and os.path.exists(exclusions_file):
    with open(exclusions_file, encoding="utf-8-sig", errors="replace") as f:
        for line in f:
            words = line.split("#", 1)[0].split()
            if len(words) == 2 and words[0] == "actor": actors.add(words[1])
            elif len(words) == 2 and words[0] == "article": articles.add(words[1])
            elif len(words) == 3 and words[0] == "link": links.add((words[1], words[2]))

def ttl(published):
    try:
        at = datetime.fromisoformat(published.replace("Z", "+00:00"))
    except ValueError:
        return int(retention.total_seconds())   # unreadable: the whole retention, as NewsMatcher does
    if at.tzinfo is None:
        at = at.replace(tzinfo=timezone.utc)
    if at > now:
        return int(retention.total_seconds())
    return int((at + retention - now).total_seconds())

def excluded(table, row):
    news = row.get("id") if table == "news" else row.get("newsid")
    if news in articles:
        return True
    if table == "news_by_actor":
        return row.get("idactor") in actors or (news, row.get("idactor")) in links
    return False

def literal(value):
    return "null" if value == "" else "'" + value.replace("'", "''") + "'"

csv.field_size_limit(10_000_000)
kept = skipped = 0
for table in tables:
    with open(os.path.join(tmp, table + ".csv"), newline="", encoding="utf-8") as f:
        for row in csv.DictReader(f):
            left = ttl(row.get("publishedat", ""))
            if left <= 0 or excluded(table, row):
                skipped += 1
                continue
            columns = ", ".join(row)
            values = ", ".join(literal(v) for v in row.values())
            print(f"INSERT INTO {ks}.{table} ({columns}) VALUES ({values}) USING TTL {left};")
            kept += 1
print(f"-- {kept} rows restored, {skipped} expired or removed", file=sys.stderr)
PY
  cqlsh "$HOST" --request-timeout=300 -f "$tmp/restore.cql" > /dev/null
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
