#!/usr/bin/env bash
# End-to-end checks for the stack started by `docker compose up -d --build` (ADR-0040).
# Each stage waits for the data it expects, and fails with a message naming the stage.
set -euo pipefail

KS=newsreel
MIN_ACTORS=${MIN_ACTORS:-60000}   # ~83,400 people in October 2026 (ADR-0046), ~73,600 once non-actors are left out (ADR-0074)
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
# The cross-actor feed (ADR-0051): every matched article also lands in its day's partition.
wait_for "the matched articles in news_by_day" 120 at_least news_by_day 1
by_day=$LAST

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
  echo "== 6. Daily refresh: the producer re-runs IndexSync at $INDEX_SYNCTIMEUTC UTC (ADR-0041), as a delta (ADR-0042)"
  refreshed() {
    local logs
    logs=$(docker compose logs --no-color producer 2>/dev/null || true)
    if grep -q "Actor-index refresh failed" <<<"$logs"; then
      grep "Actor-index refresh failed" <<<"$logs" | tail -1
    fi
    grep -q "Daily actor-index refresh done:" <<<"$logs"
  }
  wait_for "the producer's scheduled index refresh" 900 refreshed
  refresh=$(docker compose logs --no-color producer | grep -o "Daily actor-index refresh done: .*" | tail -1)
  echo "  $refresh"
  # Minutes after the first full index, almost nothing has changed: a delta sync must find
  # the bulk unchanged. A full republish would report 0 unchanged.
  unchanged=$(grep -oE "[0-9]+ unchanged" <<<"$refresh" | grep -oE "[0-9]+" || true)
  if [[ -z "$unchanged" || "$unchanged" -lt "$MIN_ACTORS" ]]; then
    echo "::error::the refresh found ${unchanged:-no} unchanged actors (want >= $MIN_ACTORS): it isn't publishing a delta"
    exit 1
  fi
  refresh=${refresh#Daily actor-index refresh done: }
fi

echo "== 7. Removal: a tombstone in ActorTopic deletes the actor from Cassandra (ADR-0042)"
victim=$(cql_retry "SELECT idActor FROM $KS.actors_by_birthday WHERE monthDay = '$today' LIMIT 1" \
  | awk 'NR > 3 && $1 ~ /^Q[0-9]+$/ { print $1; exit }')
if [[ -z "$victim" ]]; then
  echo "::error::no actor born on $today to remove"
  exit 1
fi
echo "  publishing a tombstone for $victim"
# null.marker turns the value "NULL" into a real null, i.e. a tombstone.
echo "$victim:NULL" | docker compose exec -T kafka /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server localhost:9092 --topic ActorTopic \
  --property parse.key=true --property key.separator=: --property null.marker=NULL
removed() {
  local a b
  a=$(count_query "SELECT count(*) FROM $KS.actors WHERE idActor = '$victim'")
  b=$(cql "SELECT idActor FROM $KS.actors_by_birthday WHERE monthDay = '$today'" 2>/dev/null | grep -c " $victim *$" || true)
  echo "  $victim: actors rows ${a:-?}, birthday rows ${b:-?}"
  [[ "$a" == "0" && "$b" == "0" ]]
}
if ! wait_for "$victim removed from actors and actors_by_birthday" 180 removed; then
  echo "::error::the tombstone wasn't applied. If actor-consumer logged 'can't be processed' for $victim, the console producer sent the text NULL instead of a tombstone (a test-tool issue, not a pipeline bug)."
  exit 1
fi
docker compose logs --no-color actor-consumer | grep "Actor removed from the index: $victim" | tail -1 || true

echo "== 8. Read API: health, born-today and an actor's news, from Cassandra (ADR-0043)"
API=${API_URL:-http://127.0.0.1:8080}
api_up() { curl -fsS --max-time 5 "$API/health" >/dev/null 2>&1; }
wait_for "the read API to answer /health" 180 api_up
born=$(curl -fsS --max-time 30 "$API/api/born-today?date=$today&limit=5&newsPerActor=2")
echo "  born-today: $(grep -o '"count":[0-9]*' <<<"$born") $(grep -o '"bornThatDay":[0-9]*' <<<"$born")"
if ! grep -qE '"count":[1-9]' <<<"$born" || ! grep -qE '"age":[0-9]+' <<<"$born"; then
  echo "::error::/api/born-today returned no actors with a typed age: $born"
  exit 1
fi
# ADR-0060: Wikidata's description reaches the API (99.9% of the index has one).
if ! jq -e '[.actors[] | select(.description != null and .description != "")] | length > 0' <<<"$born" >/dev/null; then
  echo "::error::no actor in /api/born-today has a description, although Wikidata gives one for 99.9% of them: $born"
  exit 1
fi
echo "  descriptions: $(jq -r '[.actors[] | "\(.name): \(.description // "-")"] | .[0]' <<<"$born")"
with_news=$(cql_retry "SELECT idActor FROM $KS.news_by_actor LIMIT 1" | awk 'NR > 3 && $1 ~ /^Q[0-9]+$/ { print $1; exit }')
actor_news=$(curl -fsS --max-time 30 "$API/api/actors/$with_news/news?limit=5")
echo "  /api/actors/$with_news/news: $(grep -o '"count":[0-9]*' <<<"$actor_news")"
if ! grep -qE '"role":"(subject|mentioned)"' <<<"$actor_news"; then
  echo "::error::/api/actors/$with_news/news has no news with a role: $actor_news"
  exit 1
fi
missing=$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 "$API/api/actors/Q999999999999")
if [[ "$missing" != "404" ]]; then
  echo "::error::an unknown actor answered $missing, not 404"
  exit 1
fi
echo "  unknown actor -> 404"

# Release 1 of the UI (ADR-0050): an actor, birthdays this week, search by name. The pages
# themselves are newsreel-web's (ADR-0072); these are the API answers they're built from.
week=$(curl -fsS --max-time 30 "$API/api/birthdays?days=7" || true)
if [[ "$(jq '.byDay | length' <<<"$week" 2>/dev/null)" != 7 ]]; then
  echo "::error::/api/birthdays didn't return 7 days: $week"
  exit 1
fi
name=$(curl -fsS --max-time 10 "$API/api/actors/$with_news" | jq -r '.name')
found_by_search() { # the search index is rebuilt every minute here (SEARCH_REFRESHINTERVAL)
  local out
  out=$(curl -fsS --max-time 10 -G --data-urlencode "q=$name" --data-urlencode "limit=20" "$API/api/search" 2>/dev/null) || return 1
  jq -e --arg id "$with_news" '.actors | any(.idActor == $id)' <<<"$out" >/dev/null
}
if ! wait_for "search finding \"$name\" ($with_news)" 180 found_by_search; then
  echo "::error::/api/search didn't find $with_news by its name; status: $(curl -fsS "$API/api/status" || true)"
  exit 1
fi
echo "  an actor, 7 days of birthdays, and search by name: $(curl -fsS "$API/api/status" | jq -r '.actorsIndexed') actors indexed"

# Release 2 (ADR-0051): the latest news across actors, with names, and who's trending.
feed=$(curl -fsS --max-time 30 "$API/api/news?limit=5" || true)
if [[ "$(jq '.count // 0' <<<"$feed" 2>/dev/null)" -lt 1 ]] \
   || ! jq -e '[.news[].actors[] | select(.name != null)] | length > 0' <<<"$feed" >/dev/null 2>&1; then
  echo "::error::/api/news has no articles with named actors: $feed"
  exit 1
fi
# ADR-0061: feed cards carry a standfirst, without a second read per article. Most feeds
# give a summary; 20 articles make it near certain at least one does.
feed20=$(curl -fsS --max-time 30 "$API/api/news?limit=20" || true)
if ! jq -e '[.news[] | select(.summary != null and .summary != "")] | length > 0' <<<"$feed20" >/dev/null; then
  echo "::error::none of the 20 latest articles in /api/news has a summary: $feed20"
  exit 1
fi
trending=$(curl -fsS --max-time 30 "$API/api/trending?days=7&limit=5" || true)
if ! jq -e '.actors | length > 0' <<<"$trending" >/dev/null 2>&1; then
  echo "::error::/api/trending ranks nobody: $trending"
  exit 1
fi
# ADR-0056: pages follow the (publishedAt, newsId) cursor, against real Cassandra. Walking a
# list in pages of 2 by following next must give exactly the list read in one go: same
# articles, same order, nothing skipped or repeated. (A last page can be empty: a full page
# always offers next.) Retried, in case a feed poll adds an article between the two reads.
pages_match_list() { # pages_match_list <path>
  local full want got="" page next="" pages=0
  full=$(curl -fsS --max-time 30 "$API$1?limit=50") || return 1
  want=$(jq -r '[.news[].newsId] | join(" ")' <<<"$full")
  while :; do
    if [[ -z "$next" ]]; then
      page=$(curl -fsS --max-time 30 "$API$1?limit=2") || return 1
    else
      page=$(curl -fsS --max-time 30 -G --data-urlencode "before=$next" --data-urlencode "limit=2" "$API$1") || return 1
    fi
    got="$got $(jq -r '[.news[].newsId] | join(" ")' <<<"$page")"
    next=$(jq -r '.next // empty' <<<"$page")
    pages=$((pages + 1))
    [[ -n "$next" && "$pages" -lt 30 ]] || break
  done
  got=$(echo $got)   # one space between ids
  # 30 pages of 2 cover the 50 read at once; compare those 50.
  [[ -n "$want" && "${got:0:${#want}}" == "$want" ]]
}
for path in /api/news "/api/actors/$with_news/news"; do
  if ! wait_for "pages of $path adding up to the whole list" 60 pages_match_list "$path"; then
    echo "::error::paging $path by its next cursor skips or repeats articles (ADR-0056)"
    exit 1
  fi
done
echo "  news pages follow their next cursor: nothing skipped or repeated"
news_page=$(curl -fsS --max-time 10 "$API/news" || true)
if ! grep -q "<title>Latest News &middot; Newsreel</title>" <<<"$news_page"; then
  echo "::error::the Latest news page /news wasn't served"
  exit 1
fi
echo "  latest news: $(jq -r '.news[0].title' <<<"$feed" | cut -c1-60)…; trending: $(jq -r '[.actors[:3][] | .name] | join(", ")' <<<"$trending")"

# Release 3 (ADR-0052): who died on this day, from the search index (built above). Some
# days of the full index could have no deaths, so a whole week is checked.
died_week=0
for offset in 0 1 2 3 4 5 6; do
  d=$(date -u -d "+$offset day" +%m-%d)
  otd=$(curl -fsS --max-time 10 "$API/api/on-this-day?date=$d&limit=3" || true)
  if ! jq -e --arg d "$d" '.date == $d and (.actors | all(.deathDate != null and .yearsAgo >= 0))' <<<"$otd" >/dev/null 2>&1; then
    echo "::error::/api/on-this-day?date=$d is malformed: $otd"
    exit 1
  fi
  died_week=$((died_week + $(jq '.diedThatDay' <<<"$otd")))
done
if [[ "$died_week" -lt 1 ]]; then
  echo "::error::/api/on-this-day found nobody who died over 7 days"
  exit 1
fi
otd_page=$(curl -fsS --max-time 10 "$API/on-this-day" || true)
if ! grep -q "<title>On This Day &middot; Newsreel</title>" <<<"$otd_page"; then
  echo "::error::the On this day page /on-this-day wasn't served"
  exit 1
fi
echo "  on this day: $died_week actors died over the next 7 dates; today, $(curl -fsS "$API/api/on-this-day?limit=1" | jq -r '.actors[0].name // "nobody"') first"

echo "== 9. Dead letters: an unprocessable record lands in DeadLetterTopic with why (ADR-0044)"
echo "e2e-poison:{this is not json" | docker compose exec -T kafka /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server localhost:9092 --topic NewsTopic --property parse.key=true --property key.separator=:
dead_lettered() {
  local out
  out=$(docker compose exec -T kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 \
    --topic DeadLetterTopic --from-beginning --timeout-ms 10000 2>/dev/null || true)
  envelope=$(grep '"originalKey":"e2e-poison"' <<<"$out" | tail -1 || true)
  [[ -n "$envelope" ]] && grep -q '"originalTopic":"NewsTopic"' <<<"$envelope" \
    && grep -q '"originalValue":"{this is not json"' <<<"$envelope"
}
if ! wait_for "the poison record's envelope in DeadLetterTopic" 180 dead_lettered; then
  echo "::error::the malformed NewsTopic record didn't reach DeadLetterTopic (see news-matcher's log)"
  exit 1
fi
echo "  envelope: $(grep -o '"consumerApp":"[^"]*"\|"exceptionClass":"[^"]*"' <<<"$envelope" | tr '\n' ' ')"
matcher_log=$(docker compose logs --no-color news-matcher 2>/dev/null || true)
if ! grep -q "sent to the dead letters and skipped" <<<"$matcher_log"; then
  echo "::error::news-matcher didn't report skipping the dead-lettered record"
  exit 1
fi
# ADR-0059: dead letters are served on the operator port only.
OPS=${OPS_URL:-http://127.0.0.1:8082}
# Captured first, then searched: `curl | grep -q` fails under pipefail when grep stops
# reading early and curl gets a broken pipe (this failed PR #20's run).
dl_api=$(curl -fsS --max-time 30 "$OPS/api/dead-letters?topic=NewsTopic" || true)
dl_page=$(curl -fsS --max-time 10 "$OPS/dead-letters.html" || true)
if ! grep -q '"originalKey":"e2e-poison"' <<<"$dl_api" || ! grep -q "<title>Dead Letters &middot; Newsreel</title>" <<<"$dl_page"; then
  echo "::error::the operator port's dead letters endpoint or page doesn't show the poison record: $dl_api"
  exit 1
fi
# On the public port they don't exist, however the path is spelled (the real Tomcat decodes
# and normalises these; a check on the raw URI let them through).
for path in /api/dead-letters /dead-letters.html /api/dead%2dletters "/api;x=y/dead-letters" /%64ead-letters.html \
    /./dead-letters.html //dead-letters.html /DEAD-LETTERS.html; do
  code=$(curl -s --path-as-is -o /dev/null -w '%{http_code}' --max-time 10 "$API$path")
  if [[ "$code" != 404 ]]; then
    echo "::error::the public port answered $code for $path: dead letters must be operator-only (ADR-0059)"
    exit 1
  fi
done
echo "  operator port: /api/dead-letters shows it ($(grep -o '"retained":[0-9]*' <<<"$dl_api")), page served; the public port answers 404, encoded paths included"

monitoring="not checked (monitoring profile not started)"
monitored=false
PROM=http://127.0.0.1:9090
if curl -fsS --max-time 5 "$PROM/-/ready" >/dev/null 2>&1; then
  echo "== 10. Monitoring: Prometheus scrapes every service, the dead letter fires its alert (ADR-0045)"
  monitored=true
  # prom <query>: the first result's value, or nothing. Output captured before parsing.
  prom() {
    local out
    out=$(curl -fsS --max-time 10 -G --data-urlencode "query=$1" "$PROM/api/v1/query" 2>/dev/null) || return 0
    jq -r '.data.result[0].value[1] // empty' <<<"$out"
  }
  # The 5 targets (producer, actor-consumer, news-matcher, read-api, cassandra-backup) are up.
  all_up() { [[ "$(prom 'count(up{job=~"pipeline|read-api|backup"} == 1)')" == 5 ]]; }
  if ! wait_for "Prometheus scraping the 5 services" 120 all_up; then
    curl -fsS "$PROM/api/v1/targets" | jq -r '.data.activeTargets[] | "  \(.labels.instance): \(.health) \(.lastError)"' || true
    exit 1
  fi
  # Every metric an alert rule reads exists in the live stack, so a renamed metric can't
  # silently disable its alert (the rule unit tests only use the names they're given).
  missing=""
  for metric in pipeline_records_processed_total pipeline_records_transient_failures_total \
      pipeline_records_dead_lettered_total kafka_consumer_fetch_manager_records_lag_max \
      pipeline_index_refreshes_total pipeline_index_last_success_seconds \
      pipeline_feed_failures_total pipeline_feed_last_success_seconds \
      http_server_requests_seconds_count \
      backup_last_success_seconds backup_last_failure_seconds backup_process_start_seconds; do
    [[ -n "$(prom "count($metric)")" ]] || missing="$missing $metric"
  done
  if [[ -n "$missing" ]]; then
    echo "::error::metrics the alert rules use are missing:$missing"
    exit 1
  fi
  echo "  every metric the alert rules read is scraped"
  # Stage 9's poison record: counted, then DeadLetterRecorded fires and reaches Alertmanager.
  dl_count=$(prom 'sum(pipeline_records_dead_lettered_total{consumer="NewsMatcher"})')
  echo "  pipeline_records_dead_lettered_total{consumer=NewsMatcher} = ${dl_count:-none}"
  alert_firing() { [[ -n "$(prom 'ALERTS{alertname="DeadLetterRecorded", alertstate="firing", consumer="NewsMatcher"}')" ]]; }
  wait_for "the DeadLetterRecorded alert firing in Prometheus" 120 alert_firing
  in_alertmanager() {
    local out
    out=$(curl -fsS --max-time 10 "http://127.0.0.1:9093/api/v2/alerts" 2>/dev/null) || return 1
    [[ "$(jq '[.[] | select(.labels.alertname == "DeadLetterRecorded")] | length' <<<"$out")" -ge 1 ]]
  }
  wait_for "Alertmanager receiving DeadLetterRecorded" 120 in_alertmanager
  discord="not configured"
  if [[ "${ALERTMANAGER_CONFIG:-}" == alertmanager.discord.yml ]]; then
    # am_discord <metric>: Alertmanager's own count for the Discord integration.
    am_discord() {
      local out
      out=$(curl -fsS --max-time 10 "http://127.0.0.1:9093/metrics" 2>/dev/null) || { echo 0; return 0; }
      awk -v m="$1" 'index($1, m "{") == 1 && $1 ~ /integration="discord"/ { s += $2 } END { print s + 0 }' <<<"$out"
    }
    # Attempts minus failures: a failed attempt is retried, so one success is what counts.
    discord_delivered() { (( $(am_discord alertmanager_notifications_total) - $(am_discord alertmanager_notifications_failed_total) >= 1 )); }
    if ! wait_for "Alertmanager delivering an alert to Discord" 180 discord_delivered; then
      echo "::error::Alertmanager couldn't notify Discord ($(am_discord alertmanager_notifications_failed_total) failed attempts): is the DISCORD_WEBHOOK_URL secret a valid webhook URL?"
      docker compose logs --no-color alertmanager 2>/dev/null | grep -i discord | tail -5 || true
      exit 1
    fi
    discord="delivered"
  fi
  if [[ -n "${INDEX_SYNCTIMEUTC:-}" && "$(prom 'sum(pipeline_index_refreshes_total{outcome="success"})')" != 1 ]]; then
    echo "::error::stage 6's refresh isn't counted in pipeline_index_refreshes_total{outcome=\"success\"}"
    exit 1
  fi
  dashboard=$(curl -fsS --max-time 10 -u "admin:${GRAFANA_ADMIN_PASSWORD:?set by the workflow}" \
    "http://127.0.0.1:3000/api/dashboards/uid/pipeline-overview" 2>/dev/null || true)
  if [[ "$(jq -r '.dashboard.title // empty' <<<"$dashboard" 2>/dev/null)" != "Pipeline overview" ]]; then
    echo "::error::Grafana didn't provision the Pipeline overview dashboard"
    exit 1
  fi
  if ! jq -e '[.dashboard.panels[] | select(.type == "row" and (.title | startswith("News backup")))] | length == 1' <<<"$dashboard" >/dev/null; then
    echo "::error::the Pipeline overview dashboard has no News backup row (ADR-0053)"
    exit 1
  fi
  echo "  Grafana serves the provisioned Pipeline overview dashboard, with its News backup row"
  monitoring="5 services scraped; DeadLetterRecorded fired and reached Alertmanager (Discord: $discord); dashboard provisioned"
fi

echo "== 11. Health: every long-running service reports healthy (Compose health checks)"
LONG_RUNNING="kafka cassandra producer actor-consumer news-matcher read-api cassandra-backup"
health() { # health <service>: its health status, e.g. healthy, starting, unhealthy
  local out
  out=$(docker compose ps --format '{{.Service}} {{.Health}}' 2>/dev/null) || return 0
  awk -v s="$1" '$1 == s { print $2 }' <<<"$out"
}
all_healthy() {
  local s
  for s in $LONG_RUNNING; do [[ "$(health "$s")" == healthy ]] || return 1; done
}
if ! wait_for "all long-running services healthy" 180 all_healthy; then
  for s in $LONG_RUNNING; do echo "  $s: $(health "$s")"; done
  echo "::error::a service isn't healthy; its health check log is in 'docker inspect'"
  exit 1
fi

echo "== 12. Backup and restore: news survives a lost table (ADR-0049); a failure is alerted (ADR-0053)"
# backup_metric <name>: its value from the daily backup container's :9404/metrics, or nothing.
backup_metric() {
  local out
  out=$(docker compose exec -T cassandra-backup bash -c \
    'exec 3<>/dev/tcp/127.0.0.1/9404 && printf "GET /metrics HTTP/1.0\r\n\r\n" >&3 && cat <&3' 2>/dev/null) || return 0
  awk -v m="$1" '$1 == m { print $2 }' <<<"$out"
}
# archives: how many backups are in ./backups (0 when none; never fails under pipefail).
archives() { { find backups -maxdepth 1 -name 'newsreel-*.tar.gz' 2>/dev/null || true; } | wc -l; }
# A backup that can't reach Cassandra must fail, leave no archive, and be reported.
archives_before=$(archives)
if docker compose run --rm -T --no-deps -e CASSANDRA_HOST=no-such-host cassandra-backup now > /dev/null 2>&1; then
  echo "::error::a backup with Cassandra unreachable reported success"
  exit 1
fi
if [[ "$(archives)" != "$archives_before" ]]; then
  echo "::error::a failed backup left an archive behind"
  exit 1
fi
last_failed() { awk -v f="$(backup_metric backup_last_failure_seconds)" -v s="$(backup_metric backup_last_success_seconds)" \
  'BEGIN { exit !(f != "" && s != "" && f > s) }'; }
if ! wait_for "backup metrics reporting the failure" 60 last_failed; then
  echo "::error::backup_last_failure_seconds doesn't show the failed backup"
  exit 1
fi
failure_alert="reported in the metrics"
if [[ "$monitored" == true ]]; then
  backup_alert() { [[ -n "$(prom 'ALERTS{alertname="BackupFailed", alertstate="firing"}')" ]]; }
  wait_for "the BackupFailed alert firing in Prometheus" 120 backup_alert
  failure_alert="BackupFailed fired"
fi
echo "  a backup with Cassandra unreachable failed, left no archive, and was $failure_alert"

backup_out=$(docker compose run --rm -T --no-deps cassandra-backup now 2>&1) || true
echo "  $(grep 'Backup written' <<<"$backup_out" | sed 's#: /backups/#: backups/#')"
archive=$(ls -t backups/newsreel-*.tar.gz 2>/dev/null | head -1 || true)
if [[ -z "$archive" ]]; then
  echo "::error::cassandra-backup wrote no archive: $backup_out"
  exit 1
fi
recovered() { ! last_failed && [[ "$(backup_metric backup_archives)" -gt "$archives_before" ]]; }
if ! wait_for "backup metrics showing the new archive" 60 recovered; then
  echo "::error::the backup metrics still report the failure after a good backup"
  exit 1
fi
if [[ "$monitored" == true ]]; then
  backup_alert_gone() { ! backup_alert; }
  wait_for "the BackupFailed alert resolving" 120 backup_alert_gone
fi
in_backup=$(( $(tar -xzOf "$archive" ./news.csv | wc -l) - 1 ))
sample=$(tar -xzOf "$archive" ./news.csv | sed -n 2p | cut -d, -f1)
if (( in_backup < 1 )); then
  echo "::error::the backup holds no news, although stage 4 stored some"
  exit 1
fi
in_backup_by_day=$(( $(tar -xzOf "$archive" ./news_by_day.csv | wc -l) - 1 ))
cql_retry "TRUNCATE $KS.news; TRUNCATE $KS.news_by_actor; TRUNCATE $KS.news_by_day" > /dev/null
echo "  tables emptied: news now $(count news) rows"
if ! restore_out=$(docker compose run --rm -T --no-deps cassandra-backup restore "/backups/$(basename "$archive")" 2>&1); then
  echo "::error::the restore failed: $restore_out"
  exit 1
fi
echo "  $restore_out" | sed "s#/backups/#backups/#"
restored() {
  local n
  n=$(count news)
  [[ -n "$n" && "$n" -ge "$in_backup" ]] || return 1
  n=$(count news_by_day)
  [[ -n "$n" && "$n" -ge "$in_backup_by_day" ]] || return 1
  grep -q "$sample" <<<"$(cql "SELECT id FROM $KS.news WHERE id = '$sample'" 2>/dev/null)"
}
if ! wait_for "the $in_backup backed-up articles back in news" 120 restored; then
  echo "::error::the restore didn't bring the news back (news has $(count news) rows, the backup $in_backup)"
  exit 1
fi
# ADR-0077: a restored row still expires two years after publication
sample_ttl=$(cql "SELECT TTL(title) FROM $KS.news WHERE id = '$sample'" 2>/dev/null | awk '$1 ~ /^[0-9]+$/ {print $1; exit}')
if [[ -z "$sample_ttl" || "$sample_ttl" -le 0 ]]; then
  echo "::error::a restored article has no TTL (got '$sample_ttl'): it would never be deleted"
  exit 1
fi
echo "  restored rows keep their expiry: $sample has $((sample_ttl / 86400)) days left"
backup="a failed backup $failure_alert, then cleared; $in_backup articles ($in_backup_by_day in the daily feed) backed up, tables emptied, all restored"

{
  echo "### End-to-end result"
  echo
  echo "| Stage | Result |"
  echo "|---|---|"
  echo "| Actors in Cassandra | $actors |"
  echo "| Born today ($today) | yes |"
  echo "| Matched articles (\`news\`) | $news |"
  echo "| Actor links (\`news_by_actor\`) | $links |"
  echo "| Daily feed (\`news_by_day\`) | $by_day |"
  echo "| Roles | $(echo $roles | tr -s ' ') |"
  echo "| Daily index refresh | $refresh |"
  echo "| Removal by tombstone | $victim deleted |"
  echo "| Read API | /health up; born-today $(grep -o '"count":[0-9]*' <<<"$born" | cut -d: -f2) actors; an actor, birthdays and search by name work |"
  echo "| Dead letters | malformed NewsTopic record in DeadLetterTopic, matcher kept going |"
  echo "| Monitoring | $monitoring |"
  echo "| Health | all of $LONG_RUNNING healthy |"
  echo "| Backup | $backup |"
} >> "$SUMMARY"
echo "All end-to-end checks passed."
