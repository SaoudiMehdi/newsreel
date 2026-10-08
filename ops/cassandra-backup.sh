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
# A failed backup touches BACKUP_DIR/.last-failure.
set -euo pipefail

HOST=${CASSANDRA_HOST:-cassandra}
KS=${CASSANDRA_KEYSPACE:-newsreel}
DIR=${BACKUP_DIR:-/backups}
KEEP=${BACKUP_KEEP_DAYS:-14}
AT=${BACKUP_TIMEUTC:-03:00}
TABLES=(news news_by_actor news_by_day)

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
  rm -rf "$tmp"
  find "$DIR" -maxdepth 1 -name 'newsreel-*.tar.gz' -mtime +"$KEEP" -delete
  echo "Backup written: $archive ($(for t in "${TABLES[@]}"; do printf '%s %s rows; ' "$t" \
    "$(($(tar -xzOf "$archive" "./$t.csv" | wc -l) - 1))"; done))"
}

restore() {
  local archive=$1 tmp
  tmp=$(mktemp -d)
  tar -xzf "$archive" -C "$tmp"
  for t in "${TABLES[@]}"; do
    cql "COPY $KS.$t FROM '$tmp/$t.csv' WITH HEADER = TRUE" > /dev/null
  done
  rm -rf "$tmp"
  echo "Restored: $archive"
}

case "${1:-}" in
  now)
    # On any failure (set -e exits), leave a marker next to the archives.
    trap 'touch "$DIR/.last-failure"; echo "Backup FAILED at $(date -u +%FT%TZ)" >&2' EXIT
    backup_once
    trap - EXIT ;;
  restore) restore "${2:?usage: cassandra-backup.sh restore <archive>}" ;;
  "")
    echo "Backing up ${TABLES[*]} daily at $AT UTC into $DIR, keeping $KEEP days"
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
