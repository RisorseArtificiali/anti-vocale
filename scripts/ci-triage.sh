#!/usr/bin/env bash
# CI failure triage + bounded self-heal (TASK-1157, the 2026-12-09 lessons).
#
# Classes (the 2026-12-09 taxonomy, five red runs):
#   NETWORK - a Gradle dependency fetch died on the network ("Could not
#             GET/HEAD <url>" on a repo host, or a network exception inside
#             the resolution chain). The code is innocent; a rerun heals it
#             (Nightly run 48356382522 and run 48318392684, both Maven
#             Central fetch blips). TASK-1213: the plugin-resolution blip
#             joins this class ("Plugin [id: '...', ...] was not found in
#             any of the following sources" with no fetch error line: the
#             runner could not reach the plugin portal and the resolution
#             error swallows the cause). Evidence: the 2026-12-19
#             release-commit run (50463309986) carried the signature at
#             attempt 1 and went green on its rerun with the same
#             coordinates; runs 49867834908 and 49695530679 (2026-12-16)
#             carry the same signature and are STILL RED; nobody reran
#             them, which is exactly the gap this class closes (they now
#             sit outside the 24h lookback; the newest-run state is what
#             release-preflight reads). Discriminator trade-off, accepted:
#             a genuinely nonexistent plugin coordinate produces the same
#             signature, gets ONE bounded rerun, then stays red and
#             reported.
#             Discriminator: "Could not find" is NOT this class. A missing
#             artifact (typo'd coordinate, vanished dependency) is a real
#             red and a rerun cannot fix it.
#   TEST    - a test task failed. NEVER auto-rerun: flake tracking stays
#             honest only while red tests stay visible (the TASK-960/1147
#             family is tracked BY its red runs).
#   BUILD   - anything else (multi-suite cascade, script step failure).
#             Report only; today's cascade reds healed with no code change.
#   NOLOGS  - the failure log could not be fetched (expired/inaccessible).
#             No class claim at all.
#
# Usage:
#   scripts/ci-triage.sh                  # report failed runs, last 24h
#   scripts/ci-triage.sh --hours 8
#   scripts/ci-triage.sh --retry-network  # + rerun NETWORK runs (attempt 1 only)
#   scripts/ci-triage.sh --notify         # macOS notification for NEW findings
#
# Cron (Mac; the log path matches the house convention in ~/Library/Logs):
#   */30 * * * * /Users/pantinor/data/repo/personal/anti-vocale/scripts/ci-triage.sh \
#     --retry-network --notify >> $HOME/Library/Logs/anti-vocale-ci-triage.log 2>&1
#
# Bounded by design: every external call runs under `timeout` (a wedged fetch
# cannot hold the cron slot past 60s, which would stack a second poller 30
# minutes later), the loop also stops starting runs past HARD_DEADLINE_S, at
# most ONE rerun per run id (attempt 1 only), and a seen-state file stops
# both the per-tick log re-fetch and the notification nag for failures a
# previous tick already reported (keyed id|attempt: a NETWORK rerun that
# fails again at attempt 2 is a fresh entry).
set -uo pipefail

# macOS cron runs with a minimal PATH that does not include the Homebrew
# prefix where gh and coreutils' timeout live (the sibling crontab entries
# hardcode binary paths for the same reason; augmenting here keeps the
# script runnable by hand).
PATH="/opt/homebrew/bin:/usr/local/bin:$PATH"

REPO="RisorseArtificiali/anti-vocale"
HOURS=24
RETRY_NETWORK=0
NOTIFY=0
# Cron safety: stop starting new runs past this budget (the maintainer's
# background-health rule: every long background command carries a deadline;
# per-call `timeout` bounds each call, this bounds the tick as a whole).
HARD_DEADLINE_S="${CI_TRIAGE_DEADLINE_S:-240}"
STATE_FILE="${CI_TRIAGE_STATE:-$HOME/.cache/anti-vocale/ci-triage.state}"

while [ $# -gt 0 ]; do
  case "$1" in
    --hours) shift; [ -n "${1:-}" ] || { echo "--hours needs a value" >&2; exit 2; }; HOURS="$1" ;;
    --retry-network) RETRY_NETWORK=1 ;;
    --notify) NOTIFY=1 ;;
    *) echo "unknown arg: $1" >&2; exit 2 ;;
  esac
  shift
done

command -v gh >/dev/null || { echo "gh not found" >&2; exit 1; }
TIMEOUT_BIN="$(command -v timeout || true)"
# run_bounded 60 gh ... : a missing timeout binary degrades to the bare call
# rather than breaking the script on hosts without coreutils.
run_bounded() {
  local dur="$1"; shift
  if [ -n "$TIMEOUT_BIN" ]; then "$TIMEOUT_BIN" "$dur" "$@"; else "$@"; fi
}

# BSD (macOS) / GNU date pair.
if cutoff=$(date -u -v-"${HOURS}"H +%Y-%m-%dT%H:%M:%SZ 2>/dev/null) || \
   cutoff=$(date -u -d "${HOURS} hours ago" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null); then :; else
  echo "cannot compute the lookback cutoff" >&2; exit 1
fi

# One line per failed run: id|attempt|workflow|sha8|title (title last so
# pipes inside commit subjects degrade harmlessly into an unused field).
# `--status completed` plus the conclusion filter (not `--status failure`):
# a timed_out run is the classic network-wedge outcome and must still be
# triaged; action_required is a pending approval, not a verdict.
runs=$(run_bounded 60 gh run list -R "$REPO" --created ">$cutoff" --limit 100 \
  --status completed \
  --json databaseId,attempt,workflowName,headSha,displayTitle,conclusion \
  --jq '.[] | select(.conclusion == "failure" or .conclusion == "timed_out" or .conclusion == "startup_failure") | "\(.databaseId)|\(.attempt)|\(.workflowName)|\(.headSha[0:8])|\(.displayTitle)"' \
  2>/dev/null) || { echo "gh run list failed (auth/network?)" >&2; exit 1; }

mkdir -p "$(dirname "$STATE_FILE")" 2>/dev/null || true
touch "$STATE_FILE" 2>/dev/null || STATE_FILE=""

# Seen-state: lines "id|attempt|recorded row". A run already recorded is
# replayed from state without a new log fetch and without re-notifying.
seen_row() {
  [ -n "$STATE_FILE" ] || return 1
  grep -m1 "^$1|$2|" "$STATE_FILE" 2>/dev/null | cut -d'|' -f3-
}
record_row() {
  [ -n "$STATE_FILE" ] || return 0
  grep -v "^$1|$2|" "$STATE_FILE" >"$STATE_FILE.tmp" 2>/dev/null || true
  printf '%s|%s|%s\n' "$1" "$2" "$3" >>"$STATE_FILE.tmp"
  mv "$STATE_FILE.tmp" "$STATE_FILE"
}

log=$(mktemp)
trap 'rm -f "$log"' EXIT

classify() {
  # TEST is checked FIRST: in this repo's workflows the test and build jobs
  # run in parallel with no needs wiring, and --log-failed concatenates both
  # jobs' logs, so one run can carry a flaky-test red AND a Maven blip.
  # NETWORK must not win that race: auto-rerunning would heal the blip and
  # hide the flake, breaking the TEST contract. A mixed run stays visible.
  if grep -qE "> Task :app:test[^ ]* FAILED|[0-9]+ tests completed, [1-9][0-9]* failed" "$log"; then
    echo TEST
  elif grep -qE "Could not (GET|HEAD|POST) 'https?://" "$log"; then
    echo NETWORK
  elif grep -qE "SocketTimeoutException|Connection reset|Read timed out|Connection refused" "$log" \
     && grep -qE "Could not resolve|Could not get resource" "$log"; then
    echo NETWORK
  # TASK-1213: the plugin-resolution blip. Brackets and quotes are
  # wildcarded to keep the ERE quotable; the id:-anchored head admits
  # every declaration shape (with version, without, with apply).
  elif grep -qE 'Plugin .id:.*was not found in any of the following sources' "$log"; then
    echo NETWORK
  # TASK-1213 follow-up: dependency-artifact resolution blips (Maven Central
  # unreachable without a fetch-error line; the 2026-12-19 junit:junit:4.13.2
  # instance on run 50528772919, healed on the second rerun's dependency pass).
  # Same class: the code is innocent, a rerun heals it. The discriminator
  # (a genuinely missing artifact) gets one bounded rerun then stays red.
  elif grep -qE "Could not resolve [a-zA-Z0-9:._-]+:[0-9]" "$log" \
     && ! grep -qE "> Task :app:test[^ ]* FAILED" "$log"; then
    echo NETWORK
  else
    echo BUILD
  fi
}

rerunned=0
reported=0
[ -n "$runs" ] || { echo "$(date -u +%FT%TZ) no failed runs in the last ${HOURS}h"; exit 0; }
echo "$(date -u +%FT%TZ) triage (last ${HOURS}h):"
while IFS='|' read -r id attempt workflow sha8 title; do
  # Budget check before each run's log fetch: fresh failures sort first in
  # gh's newest-first listing, so old backlog cannot starve them.
  if [ "$SECONDS" -gt "$HARD_DEADLINE_S" ]; then
    echo "  hard deadline (${HARD_DEADLINE_S}s) reached; remaining runs untriaged"
    break
  fi
  if prev=$(seen_row "$id" "$attempt"); then
    echo "  SEEN      $id $workflow $sha8 (already reported): $prev"
    continue
  fi
  if ! run_bounded 60 gh run view "$id" -R "$REPO" --log-failed >"$log" 2>/dev/null; then
    # No class claim and NO state record: a fetch timeout or a log still
    # processing must be retried on the next tick, not replayed forever.
    echo "  NOLOGS    $id $workflow $sha8 (logs unavailable this tick; will retry)"
    reported=$((reported + 1))
    continue
  fi
  cls=$(classify)
  case "$cls" in
    NETWORK)
      if [ "$RETRY_NETWORK" -eq 1 ]; then
        if [ "$attempt" -le 1 ]; then
          if run_bounded 60 gh run rerun "$id" -R "$REPO" --failed >/dev/null 2>&1; then
            row="NETWORK $id $workflow $sha8 -> RERUN DISPATCHED (attempt $attempt)"
            rerunned=$((rerunned + 1))
          else
            row="NETWORK $id $workflow $sha8 -> rerun FAILED to dispatch (already running?)"
            reported=$((reported + 1))
          fi
        else
          row="NETWORK $id $workflow $sha8 -> rerun skipped (attempt $attempt: already self-healed once, needs a human)"
          reported=$((reported + 1))
        fi
      else
        row="NETWORK $id $workflow $sha8 -> rerun candidate: gh run rerun $id -R $REPO --failed"
        reported=$((reported + 1))
      fi
      ;;
    TEST)
      # Kotlin backtick test names contain spaces, so the method run extends
      # to the trailing FAILED marker, not the next space.
      row="TEST $id $workflow $sha8 -> NOT auto-rerun (flake tracking): $(grep -oE '[A-Za-z0-9_.$]+Test > .+ FAILED' "$log" | sed 's/ FAILED$//' | sort -u | head -3 | tr '\n' ';')"
      reported=$((reported + 1))
      ;;
    BUILD)
      row="BUILD $id $workflow $sha8 -> needs a look: $(grep -oE '> Task :[^ ]+ FAILED|##\[error\].*' "$log" | sed 's/^> Task ://' | sort -u | head -3 | tr '\n' ';')"
      reported=$((reported + 1))
      ;;
  esac
  echo "  $row"
  echo "             ${title:0:60}"
  record_row "$id" "$attempt" "$row"
done <<<"$runs"

# Prune state entries whose runs left the failure window, so the file
# tracks the live backlog instead of growing forever.
if [ -n "$STATE_FILE" ] && [ -s "$STATE_FILE" ]; then
  : >"$STATE_FILE.tmp"
  while IFS='|' read -r sid srest; do
    [ -n "$sid" ] || continue
    grep -q "^$sid|" <<<"$runs" && printf '%s|%s\n' "$sid" "$srest" >>"$STATE_FILE.tmp"
  done <"$STATE_FILE"
  mv "$STATE_FILE.tmp" "$STATE_FILE"
fi

if [ "$NOTIFY" -eq 1 ] && [ "$reported" -gt 0 ]; then
  run_bounded 5 osascript -e "display notification \"anti-vocale CI: $rerunned rerunned, $reported need eyes\" with title \"ci-triage\"" >/dev/null 2>&1 || true
fi
exit 0
