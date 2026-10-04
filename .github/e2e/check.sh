#!/usr/bin/env bash
# End-to-end checks for the stack started by `docker compose up -d --build` (ADR-0040).
# Each stage waits for the data it expects, and fails with a message naming the stage.
set -euo pipefail

KS=imdb_keyspace2
MIN_ACTORS=${MIN_ACTORS:-70000}   # the index held ~79,700 actors in September 2026
SUMMARY=${GITHUB_STEP_SUMMARY:-/dev/null}

cql() {
  docker compose exec -T cassandra cqlsh --request-timeout=120 -e "$1"
}

# Runs a query, retrying 3 times; fails only if every attempt fails.
cql_retry() {
  local attempt
  for attempt in 1 2 3; do
    cql "$1" && return 0
    echo "  (query attempt $attempt failed)" >&2
    sleep 5
  done
  return 1
}

# Runs a count(*) query and prints the number, or nothing if it fails. Never fails itself:
# a full-table count can time out while a consumer is still writing, which must mean "try
# again", not "abort the checks". Retries 3 times and shows cqlsh's error.
count_query() {
  local out attempt
  for attempt in 1 2 3; do
    if out=$(cql "$1" 2>&1); then
      awk '/^ *[0-9]+ *$/ { print $1; exit }' <<<"$out"
      return 0
    fi
    echo "  (count attempt $attempt failed: $(tail -1 <<<"$out"))" >&2
    sleep 5
  done
  return 0
}

count() {
  count_query "SELECT count(*) FROM $KS.$1"
}

# wait_for <description> <timeout seconds> <command...>: retries every 15 s until the
# command succeeds.
wait_for() {
  local what=$1 timeout=$2; shift 2
  local start=$SECONDS
  until "$@"; do
    if (( SECONDS - start > timeout )); then
      echo "::error::Timed out after ${timeout}s waiting for: $what"
      return 1
    fi
    sleep 15
  done
  echo "OK after $(( SECONDS - start ))s: $what"
}

LAST=""  # the last count at_least read, reused for the summary

at_least() { # at_least <table> <n>
  local n
  n=$(count "$1")
  LAST=$n
  echo "  $1: ${n:-?} rows (want >= $2)"
  [[ -n "$n" && "$n" -ge "$2" ]]
}

echo "== 1. Index: index-sync builds the actor index from Wikidata and publishes it"
# `docker compose up -d` usually returns after index-sync has already exited (news-matcher
# depends on it), and `docker compose wait` only sees running containers, so read the
# one-shot container's state and exit code instead.
index_sync_state() {
  docker compose ps -a --format '{{.State}} {{.ExitCode}}' index-sync
}
index_sync_exited() {
  local s
  s=$(index_sync_state)
  echo "  index-sync: ${s:-no container}"
  [[ "$s" == exited* ]]
}
wait_for "index-sync to finish" 900 index_sync_exited
if [[ "$(index_sync_state)" != "exited 0" ]]; then
  echo "::error::index-sync failed (QLever unreachable, its answer rejected, or out of memory: see its log)"
  exit 1
fi

echo "== 2. Actors: actor-consumer writes the index to Cassandra"
wait_for "at least $MIN_ACTORS actors in Cassandra" 1200 at_least actors "$MIN_ACTORS"
actors=$LAST

echo "== 3. Birthdays: today's actors are one partition read"
today=$(date -u +%m-%d)
born_today() {
  local n
  n=$(count_query "SELECT count(*) FROM $KS.actors_by_birthday WHERE monthDay = '$today'")
  echo "  actors_by_birthday['$today']: ${n:-?} rows"
  [[ -n "$n" && "$n" -ge 1 ]]
}
wait_for "actors born on $today" 300 born_today
cql "SELECT name, birthDate, sitelinks FROM $KS.actors_by_birthday WHERE monthDay = '$today' LIMIT 5" || true

echo "== 4. News: the producer publishes feed articles, news-matcher stores the matched ones"
wait_for "at least one matched article" 900 at_least news 1
news=$LAST
links=$(count news_by_actor)

echo "== 5. Roles: every stored actor link is labelled subject or mentioned (ADR-0039)"
if ! roles=$(cql_retry "SELECT role FROM $KS.news_by_actor LIMIT 5000" | awk 'NR > 3 && NF == 1 { print $1 }' | sort | uniq -c); then
  echo "::error::couldn't read news_by_actor.role (cqlsh failed 3 times)"
  exit 1
fi
echo "$roles"
if ! grep -q ' subject$' <<<"$roles"; then
  echo "::error::no news_by_actor row has role = subject"
  exit 1
fi
if grep -qv -E ' (subject|mentioned)$' <<<"$roles"; then
  echo "::error::news_by_actor has rows whose role isn't subject or mentioned (null means NewsMatcher didn't set it)"
  exit 1
fi
cql "SELECT idActor, role, title FROM $KS.news_by_actor LIMIT 10" || true

refresh="not checked (INDEX_SYNCTIMEUTC unset)"
if [[ -n "${INDEX_SYNCTIMEUTC:-}" ]]; then
  echo "== 6. Daily refresh: the producer re-runs IndexSync at $INDEX_SYNCTIMEUTC UTC (ADR-0041)"
  refreshed() {
    local logs
    logs=$(docker compose logs --no-color producer 2>/dev/null || true)
    if grep -q "Actor-index refresh failed" <<<"$logs"; then
      grep "Actor-index refresh failed" <<<"$logs" | tail -1
    fi
    grep -q "Daily actor-index refresh published" <<<"$logs"
  }
  wait_for "the producer's scheduled index refresh" 900 refreshed
  refresh=$(docker compose logs --no-color producer | grep -o "Daily actor-index refresh published [0-9]* actors" | tail -1)
  echo "  $refresh"
fi

{
  echo "### End-to-end result"
  echo
  echo "| Stage | Result |"
  echo "|---|---|"
  echo "| Actors in Cassandra | $actors |"
  echo "| Born today ($today) | yes |"
  echo "| Matched articles (\`news\`) | $news |"
  echo "| Actor links (\`news_by_actor\`) | $links |"
  echo "| Roles | $(echo $roles | tr -s ' ') |"
  echo "| Daily index refresh | $refresh |"
} >> "$SUMMARY"
echo "All end-to-end checks passed."
