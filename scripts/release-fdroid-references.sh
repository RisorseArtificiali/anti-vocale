#!/usr/bin/env bash
# One-command F-Droid reference flow, split in two phases around the ~3h
# build (the sherpa source compile for 3 ABIs measured 3h02m on v1.12.0 and
# 3h20m on v1.12.1; the old 25-50 min figures were stale). Every phase
# boundary is a gate that already exists as a script; this orchestrator only
# chains them and stops at the first red (exit nonzero).
#
#   prepare   mirror sync (fetches the fork; gate A validates local state) ->
#             gate A (pre-dispatch checker) -> stale-asset cleanup -> dispatch
#   finalize  gate C (job success, signed URLs, fork==mirror, clean tree) ->
#             fork push if local recipe commits are pending -> pipeline status
#             for THIS recipe SHA (+ retry if a write token is configured)
#
# Usage: scripts/release-fdroid-references.sh {prepare|finalize} vX.Y.Z [commit]
#        (prepare also takes --offline and --skip-ci-check, in any position)
#   prepare vX.Y.Z <sha>   BUILD-FIRST (TASK-446, the default flow): dispatch
#                          `-f commit=<sha>` before any tag exists; the run
#                          uploads every release asset as artifacts. Afterwards
#                          scripts/release-create.sh vX.Y.Z <run-id> makes tag +
#                          release + binaries public in one act, then finalize.
#   prepare vX.Y.Z         LEGACY tag flow: dispatch `-f tag=vX.Y.Z` (the
#                          workflow creates the release itself). Kept as the
#                          fallback; the checkupdates bot can race it.
# Env:
#   DRY_RUN=1            print the side-effecting actions instead of running
#                        (exported to the sync script: its dry run is real too)
#   GL_TOKEN_WRITE=path  token file with Pipeline:Update scope; enables the
#                        GitLab retry. Without it the script prints the retry
#                        button URL and exits nonzero on a red pipeline.
#
# Why each gate (2026-08-31, all paid for once):
#   mirror     the workflow clones the MIRROR, not the fork; a mirror one
#              commit behind builds the wrong recipe
#   gate A     dispatching against a workflow whose NDK map lived only in the
#              working tree; the checker reads origin/main
#   cleanup    stale signed APKs left on the release become F-Droid's
#              binary: targets if anything reuses them
#   gate C     pushing the fork before the reference build finished is the
#              race that 404'd the fdroiddata pipeline
#   sha poll   a per-branch poll reads the PREVIOUS release's pipeline on a
#              long-lived recipe branch; the sha filter pins this release

set -euo pipefail

# TASK-633: this script's directory (the patterns module lives beside it).
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

HERE="$(cd "$(dirname "$0")" && pwd)"
APP_REPO="$(cd "$HERE/.." && pwd)"
REPO="RisorseArtificiali/anti-vocale"
GL_PROJECT="paoloantinori%2Ffdroid-data"
FORK_CHECKOUT="${FORK_CHECKOUT:-$HOME/data/repo/personal/fdroid-data}"
HERE_FDREF="$(cd "$(dirname "$0")" && pwd)"
. "$HERE_FDREF/fossil-guard.sh"
RECIPE_REL="metadata/com.antivocale.app.yml"
GL_TOKEN_READ="${GL_TOKEN_READ:-$HOME/.config/gl-token}"

say() { echo "== $*"; }
# Repeated by fail() and the success exit so a skipped CI verdict cannot scroll
# away (a bare set -e abort skips it). Not an EXIT trap: bash 3.2 then exits 0
# on an unbound-variable abort.
warn_ci_skipped() {
  if [ "${SKIP_CI:-0}" = "1" ]; then echo "WARN CI verdict NOT checked (--skip-ci-check)"; fi
}
fail() { echo "FAIL: $*" >&2; warn_ci_skipped; exit 1; }
run() {
  if [ "${DRY_RUN:-0}" = "1" ]; then echo "DRY: $*"; else "$@"; fi
}
usage() { echo "usage: $0 {prepare vX.Y.Z [commit] [--offline] [--skip-ci-check] | finalize vX.Y.Z}" >&2; exit 2; }

OFFLINE=0
SKIP_CI=0
# 2026-12-22: --offline forwards to release-preflight.sh (side-branch
# releases have no CI run for the SHA; the maintainer runs the local
# battery instead, as the premortem record documents). --skip-ci-check
# forwards too and is the narrower one: it skips only the CI verdict.
# Flags are taken out of the positionals, so they can never be read as one.
POSITIONAL=()
for arg in "$@"; do
  case "$arg" in
    --offline) OFFLINE=1 ;;
    --skip-ci-check) SKIP_CI=1 ;;
    *) POSITIONAL+=("$arg") ;;
  esac
done
# The + form: an empty array under set -u aborts bash 3.2.
set -- ${POSITIONAL[@]+"${POSITIONAL[@]}"}
PHASE="${1:-}"
TAG="${2:-}"
COMMIT="${3:-}"
[ -n "$PHASE" ] && [ -n "$TAG" ] || usage
[ "$#" -le 3 ] || usage
case "$PHASE" in prepare | finalize) ;; *) usage ;; esac
# finalize takes no commit arg: by then tag + release exist (release-create.sh
# ran), and gate C resolves everything from the tag.
[ "$PHASE" = "finalize" ] && [ -n "$COMMIT" ] && usage
[ "$PHASE" = "finalize" ] && [ "$OFFLINE$SKIP_CI" != "00" ] && usage
# A short hash fails the workflow's checkout-by-name two refspecs and burns a
# ~3h dispatch (the 1.13.0 first-dispatch incident): require the full SHA.
if [ -n "$COMMIT" ] && ! printf '%s' "$COMMIT" | grep -qE '^[0-9a-f]{40}$'; then
  echo "FAIL: commit must be a full 40-char SHA, got '$COMMIT'" >&2
  exit 1
fi

cd "$APP_REPO"

if [ "$PHASE" = "prepare" ]; then
  # TASK-683.1: preflight is phase 0 of prepare. Refusing before the mirror
  # sync and the dispatch turns a mid-run CI failure into a local, seconds-
  # cost stop. Read-only, so it runs under DRY_RUN too.
  say "phase 0/4: release preflight"
  PREFLIGHT_ARGS=(--tag "$TAG")
  if [ -n "$COMMIT" ]; then
    PREFLIGHT_ARGS+=(--commit "$COMMIT")
  fi
  [ "$OFFLINE" = "1" ] && PREFLIGHT_ARGS+=(--offline)
  [ "$SKIP_CI" = "1" ] && PREFLIGHT_ARGS+=(--skip-ci-check)
  if ! "$HERE/release-preflight.sh" "${PREFLIGHT_ARGS[@]}"; then
    fail "release-preflight.sh exited nonzero: fix the named blocker(s) above before dispatching (the exit code, not the text, is the verdict)"
  fi
  warn_ci_skipped

  # TASK-976 phase 0.5: the upstream probe and the lane-base guard. The
  # v1.16.0 incident: our lane rode the fork's FOSSIL master, duplicated
  # changes that had landed upstream, and the weblate merge-conflict job
  # failed on the conflict with ourselves. Two deterministic stops here:
  # (a) the probe reports whether the bot already landed this version, so
  #     the operator knows a lane may be unnecessary before doing anything;
  # (b) when a lane IS in play, its base must BE upstream/master: the
  #     merge-base must equal upstream/master's tip, not merely contain it;
  #     that makes the fossil base and a previous-lane chain both fail
  #     loudly at prepare instead of at fdroiddata's CI.
  say "phase 0.5/4: upstream bot probe"
  UPSTREAM_PROBE="$("$HERE/check-upstream-recipe.sh" "$TAG")" && PROBE_RC=0 || PROBE_RC=$?
  echo "$UPSTREAM_PROBE"
  case "$PROBE_RC" in
    0) say "bot already landed $TAG upstream and the cross-check is green: a fork lane adds nothing on fdroiddata's side (finalize will skip the push); the dispatch below is still needed for OUR signed assets" ;;
    1) fail "upstream carries $TAG but its recipe is RED (wrong pin or dead URLs): the correction-MR path is the right fix; inspect check-upstream-recipe.sh output above before anything else" ;;
    3) say "bot has not landed $TAG yet: the lane is the reference path" ;;
    *) fail "upstream probe itself failed (exit $PROBE_RC): never guess the bot's state" ;;
  esac

  say "phase 0.5/4: lane-base guard (upstream/master or nothing)"
  git -C "$FORK_CHECKOUT" remote get-url upstream >/dev/null 2>&1 ||
    git -C "$FORK_CHECKOUT" remote add upstream "https://gitlab.com/fdroid/fdroiddata.git"
  if ! git -C "$FORK_CHECKOUT" fetch -q upstream master; then
    fail "the upstream master fetch failed (transient network, VPN, or GitLab blip): retry prepare; do not confuse this with a lane-base violation"
  fi
  UP_TIP="$(git -C "$FORK_CHECKOUT" rev-parse upstream/master)"
  BASE_TIP="$(git -C "$FORK_CHECKOUT" merge-base HEAD upstream/master)"
  BRANCH="$(git -C "$FORK_CHECKOUT" rev-parse --abbrev-ref HEAD)"
  if [ "$BASE_TIP" != "$UP_TIP" ]; then
    # The base matters only when a lane will be PUSHED (probe 3: the bot has
    # not landed) or CORRECTED (probe 1: upstream carries a red recipe). When
    # the bot already landed green (probe 0), the fork branch is irrelevant
    # to fdroiddata - a stale base must not block the dispatch that still
    # produces OUR signed assets (code-review finding 2026-11-10).
    if [ "$PROBE_RC" = "0" ]; then
      say "WARNING: fork checkout '$BRANCH' is not upstream/master-based; irrelevant now (upstream already carries $TAG), but recreate from upstream/master before the next lane flow"
    else
      fail "fork checkout is on '$BRANCH' whose merge-base with upstream/master is NOT upstream/master's tip (fossil base or a previous-lane chain: the weblate rebase will conflict with landed changes). Fix: git -C $FORK_CHECKOUT checkout -b anti-vocale-${TAG#v} upstream/master && regenerate with new-fdroid-version.py"
    fi
  else
    say "lane '$BRANCH' is upstream/master plus local commits (merge-base == upstream tip)"
  fi

  say "phase 1/4: mirror sync (fetches the fork; the remote is written only at finalize)"
  DRY_RUN="${DRY_RUN:-0}" "$HERE/sync-fdroid-mirror.sh"

  say "phase 2/4: gate A (pre-dispatch checker, reads origin/main)"
  # EXPECT_COMMIT set = build-first: the recipe trio must point at the
  # dispatched SHA; the tag is not required to exist (and must agree if it
  # does). Empty in the legacy flow; the prefix shadows any inherited value.
  SKIP_BINARY_URLS=1 EXPECT_COMMIT="${COMMIT:-}" "$HERE/check-fdroid-release.sh" "$TAG" "$FORK_CHECKOUT"

  say "phase 3/4: stale-asset cleanup on release $TAG"
  # Build-first normally has no release yet (gate A accepts an absent tag OR
  # one already at the dispatched SHA), so skip the asset probes in that mode.
  # Re-prepare AFTER publishing must go through release-create.sh guard 1,
  # which refuses an existing tag; the unconditional legacy cleanup below
  # covers re-dispatches of an already-published release.
  if [ -n "$COMMIT" ]; then
    say "build-first: skipping stale-asset probes (no release expected before the publish act)"
  else
    # one snapshot, and a loud failure if the listing itself breaks: a silent
    # empty list would skip the cleanup (the stale APKs would stay and become
    # F-Droid's binary: targets, the exact incident this phase exists for).
    # Match by pattern on the REAL names: an ABI added to the workflow must not
    # depend on a second list here being updated too.
    # A MISSING release is the normal first-dispatch state (the workflow creates
    # it via softprops/action-gh-release when uploading): nothing can be stale
    # on a release that does not exist yet. Distinguish by HTTP code so a broken
    # gh auth still fails loudly instead of masquerading as a fresh release
    # (found on v1.11.1's first dispatch).
    if ! ASSETS="$(gh release view "$TAG" -R "$REPO" --json assets --jq '.assets[].name' 2>/dev/null)"; then
      # capture first: under pipefail the api|grep pipeline would inherit gh's
      # exit 1 even when the grep matches.
      api_msg="$(gh api "repos/$REPO/releases/tags/$TAG" 2>&1 || true)"
      if grep -q "Not Found (HTTP 404)" <<<"$api_msg"; then
        say "release $TAG does not exist yet (first dispatch): nothing to clean"
      else
        fail "cannot list assets of release $TAG (gh auth/release problem)"
      fi
      ASSETS=""
    fi
    STALE="$(grep -E '^app-fdroid-.*-release(-unsigned)?\.apk$' <<<"$ASSETS" || true)"
    if [ -n "$STALE" ]; then
      while IFS= read -r asset; do
        run gh release delete-asset "$TAG" "$asset" -R "$REPO" --yes
      done <<<"$STALE"
    else
      say "no stale app-fdroid assets on $TAG"
    fi
  fi

  # TASK-1214: the Maven 429 stagger (v1.17.0, run 44831005775) made
  # mechanical. Two runs resolving the full dependency graph from one
  # runner IP inside the same minute get 429'd by Maven Central, and the
  # reference dispatch is exactly the second such run when another one is
  # still mid-resolution. Both workflows that do this on main count: a push
  # run of ci.yml (TASK-1251) and a dispatch of android-release.yml (its
  # test and build jobs run on every dispatch). Wait for the youngest active
  # one to clear dependency resolution (bounded: the window is the first 12
  # minutes of an in_progress run) before dispatching.
  newest_run_of() {
    gh run list -R "$REPO" --branch main --workflow "$1" --event "$2" \
      --limit 5 --json status,createdAt \
      --jq '.[] | "\(.status) \(.createdAt)"'
  }
  # Prints "status createdAt" of the youngest active run of the two, or of the
  # youngest run when neither is active (ISO instants sort as strings).
  newest_main_run() {
    local ci dispatch
    ci="$(newest_run_of ci.yml push)" || return 1
    dispatch="$(newest_run_of android-release.yml workflow_dispatch)" || return 1
    printf '%s\n%s\n' "$ci" "$dispatch" | awk '
      NF {
        active = ($1 == "in_progress" || $1 == "queued")
        if (best == "" || active > best_active || (active == best_active && $2 > best_at)) {
          best = $0; best_active = active; best_at = $2
        }
      }
      END { print best }'
  }
  # gh emits fractional seconds ("...T08:07:20.6764200Z") the strict date
  # parses choke on; strip them. BSD/GNU date pair (ci-triage's shape):
  # prepare can run on bird (GNU), where date -j does not exist.
  run_age_epoch() {
    local started_s
    started_s="$(date -ju -f "%Y-%m-%dT%H:%M:%SZ" "$1" +%s 2>/dev/null || true)"
    if [ -z "$started_s" ]; then
      started_s="$(date -d "$1" +%s 2>/dev/null || true)"
    fi
    echo "$started_s"
  }
  # The stagger is best-effort: a gh failure does not block the dispatch,
  # but it is reported, never read as "nothing running".
  if ! newest="$(newest_main_run)"; then
    say "WARN: stagger NOT checked: gh run list failed for ci.yml or android-release.yml (auth/network?); dispatching without the Maven 429 wait"
    newest=""
  fi
  if [ -n "$newest" ]; then
    status="${newest%% *}"
    started="$(sed 's/\.[0-9]*Z$/Z/' <<<"$(cut -d' ' -f2- <<<"$newest")")"
    started_s="$(run_age_epoch "$started")"
    if { [ "$status" = "in_progress" ] || [ "$status" = "queued" ]; } && [ -n "$started_s" ]; then
      age_min=$(( ( $(date +%s) - started_s ) / 60 ))
      if [ "$age_min" -lt 12 ]; then
        if [ "${DRY_RUN:-0}" = "1" ]; then
          say "DRY: would wait out the Maven 429 stagger window (run is ${age_min}min old)"
        else
          say "stagger: newest main run is ${age_min}min old and $status; waiting out the Maven 429 window"
        polls=0
        poll_failed=0
        while [ "$age_min" -lt 12 ] && [ "$polls" -lt 15 ]; do
          polls=$((polls + 1))
          sleep 60
          if ! newest="$(newest_main_run)"; then
            poll_failed=1
            break
          fi
          status="${newest%% *}"
          started="$(sed 's/\.[0-9]*Z$/Z/' <<<"$(cut -d' ' -f2- <<<"$newest")")"
          started_s="$(run_age_epoch "$started")"
          # An unparsable poll breaks, not spins: a stale age_min must not
          # loop forever.
          { [ "$status" != "in_progress" ] && [ "$status" != "queued" ]; } && break
          [ -z "$started_s" ] && break
          age_min=$(( ( $(date +%s) - started_s ) / 60 ))
        done
        if [ "$poll_failed" = "1" ]; then
          say "WARN: stagger wait cut short: gh run list failed mid-wait; the Maven 429 window is NOT confirmed clear"
        else
          say "stagger window cleared (status: $status)"
        fi
        fi
      fi
    fi
  fi

  say "phase 4/4: dispatch reference build"
  # Taken BEFORE the dispatch (the run can be created before gh returns) and
  # backdated 2s against clock skew; BSD date -r, GNU date -d @epoch.
  t0_epoch=$(( $(date -u +%s) - 2 ))
  DISPATCH_T0="$(date -u -r "$t0_epoch" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null ||
    date -u -d "@$t0_epoch" +%Y-%m-%dT%H:%M:%SZ)"
  if [ -n "$COMMIT" ]; then
    run gh workflow run android-release.yml -f commit="$COMMIT" -R "$REPO"
  else
    run gh workflow run android-release.yml -f tag="$TAG" -R "$REPO"
  fi
  say "monitor: https://github.com/$REPO/actions (reproducible job: ~3h, sherpa compiles from source for 3 ABIs)"
  if [ -n "$COMMIT" ]; then
    # Best-effort run-id capture for release-create.sh (its --run-id is
    # explicit because dispatch inputs are not queryable afterwards). The
    # listing can lag the dispatch; if the poll misses, the manual gh run
    # list below is the fallback. Skipped under DRY_RUN: no dispatch happened,
    # so the listing would return the PREVIOUS release's run id.
    RUN_ID=""
    if [ "${DRY_RUN:-0}" = "1" ]; then
      say "DRY: would poll for the dispatch run id pinned to $COMMIT"
    else
      # Pin the id in TIME, not by --commit: gh run list --commit filters on
      # headSha (the main tip at dispatch time, which for a build-first
      # dispatch is NOT the anchor: empirically it returned the PREVIOUS
      # no-op run at 1.14.0). The first run created at/after the dispatch
      # moment is ours; older entries are previous releases (2026-10-09).
      # gh --jq takes no --arg: the instant rides $ENV. A failing listing is
      # retried and reported apart from "no run listed yet".
      list_failed=0
      for _ in 1 2 3 4 5; do
        sleep 3
        if RUN_ID=$(T0="$DISPATCH_T0" gh run list -R "$REPO" --workflow=android-release.yml \
          --event workflow_dispatch --limit 5 --json databaseId,createdAt \
          --jq '[.[] | select(.createdAt >= $ENV.T0)] | last | .databaseId // empty'); then
          list_failed=0
          [ -n "$RUN_ID" ] && break
        else
          list_failed=1
          RUN_ID=""
        fi
      done
      if [ "$list_failed" = "1" ]; then
        say "dispatch run id: CAPTURE FAILED (gh run list errored, see stderr above; the dispatch itself was sent)"
      else
        say "dispatch run id: ${RUN_ID:-NOT CAPTURED (gh run list --event workflow_dispatch, first run created after $DISPATCH_T0)}"
      fi
      # Early no-op detection (2026-10-09, run 37921765037): a skipped signing
      # job keeps the RUN green, and gh run watch --exit-status exits 0 on it.
      # The verdict asserts the JOB verdict, not the run verdict: a skip is
      # caught ~2 min after dispatch instead of at the publish act.
      if [ -n "$RUN_ID" ]; then
        verdict=0
        "$HERE/release-run-verdict.sh" "$RUN_ID" --wait 5 || verdict=$?
        case "$verdict" in
          0) say "signing job confirmed; ~3h to green" ;;
          2) say "signing job not yet decided after 5 min; check the run manually" ;;
          3) say "WARN: could not read the run to verify the signing job (gh error); verify manually before the ~3h window matters" ;;
          *) fail "the dispatched run will NOT sign the reference APKs (see the verdict above); fix the workflow before burning the ~3h window" ;;
        esac
      else
        say "WARN: run id not captured; verify the signing job manually: scripts/release-run-verdict.sh <id>"
      fi
    fi
    say "when green: scripts/release-create.sh $TAG --run-id <id> --commit $COMMIT"
    say "before create: scripts/release-run-verdict.sh <id> must print VERDICT OK"
    say "then: scripts/release-fdroid-references.sh finalize $TAG"
  else
    say "when green: scripts/release-fdroid-references.sh finalize $TAG"
  fi
  warn_ci_skipped
  exit 0
fi

# ------------------------------ finalize -----------------------------------

say "phase 1/3: gate C (job success, signed URLs, fork==mirror, clean tree)"
"$HERE/verify-github-workflow-before-recipe-push.sh" "$TAG"

# BOT-FIRST (TASK-525, the v1.12.1 lesson): with build-first ordering the
# tag and its signed assets appear atomically, so fdroiddata's checkupdates
# bot can land this release's recipe on master directly (it did: commit
# 97972ae793 for 1.12.1). When master's recipe content already equals ours,
# the fork push and the MR are a no-op: skip them instead of pushing a
# branch nobody needs to merge. A real difference (typically a stale srclib
# pin copied forward by the bot after a sherpa bump) falls through to the
# normal push+MR path as the correction.
#
# The comparison is ONE raw-file GET (30KB), not a git fetch of fdroiddata
# master into this checkout: finalize gets re-run while watching pipelines,
# and each re-run would otherwise pay a full-repo catch-up fetch.
#
# Normalization: the two inert lines new-fdroid-version.py strips from NEW
# blocks (the sdkmanager r27c prebuild line and the dead `zip` apt entry)
# are cosmetic, and the bot clones blocks VERBATIM, so a bot-landed master
# keeps carrying them while our generated blocks do not. A raw diff would
# then never match again; stripping both known-cosmetic patterns from BOTH
# sides keeps the skip reachable without widening it to version fields or
# any build-relevant line.
normalize_recipe() {
  # TASK-633: the inert-line list has one owner, scripts/fdroid_recipe_patterns.py
  # (shared with new-fdroid-version.py); a divergence there breaks this
  # comparison silently. NOTE -c (not a heredoc): a `python3 - <<PY` heredoc
  # makes the SCRIPT the stdin, so sys.stdin.read() returns empty and both
  # sides normalize to "" (the comparison would always match, green no-op).
  python3 -c "
import re, sys
sys.path.insert(0, '${SCRIPT_DIR}')
from fdroid_recipe_patterns import INERT_LINE_PATTERNS, INERT_LITERAL_REPLACES
text = sys.stdin.read()
for _, pattern in INERT_LINE_PATTERNS:
    text = re.sub(pattern, '', text, flags=re.M)
for _, old_lit, new_lit in INERT_LITERAL_REPLACES:
    text = text.replace(old_lit, new_lit)
sys.stdout.write(text)
"
}
# TASK-976: the STRUCTURAL bot-first gate, before the content comparison
# below. The v1.16.0 incident: our fossil-based lane differed from the
# landed master content, the content-comparison skip stayed unreachable,
# the fork push ran, and fdroiddata's weblate job failed on the duplicate.
# Policy, from the probe's exit code: present+green -> NO push even when
# our generated content differs (upstream's landed version IS the recipe;
# a fork branch would only conflict with it); present+red -> fall through
# to the push path (the correction MR is exactly right); absent -> normal
# push. Exit 4 (probe failure) also falls through: the content comparison
# below gets the final word, unchanged.
UP_PROBE_OUT="$("$HERE/check-upstream-recipe.sh" "$TAG")" && UP_PROBE_RC=0 || UP_PROBE_RC=$?
echo "$UP_PROBE_OUT"
if [ "$UP_PROBE_RC" = "0" ]; then
  say "upstream carries $TAG and validates green: no fork push, no MR (a fork branch would duplicate landed changes and fail the weblate rebase)"
  say "watch the fdroiddata master pipeline for the build of $TAG"
  say "then close the day: scripts/check-postrelease.sh $TAG must print POST-RELEASE STATE OK (the upstream leg may WARN until the bot lands; re-run)"
  exit 0
fi
[ "$UP_PROBE_RC" = "1" ] &&
  say "WARNING: upstream carries $TAG but its recipe is red; continuing on the correction-MR path"

MASTER_RAW=""
# Anonymous API against fdroid/fdroiddata (note: no hyphen; the fork is
# fdroid-data, the upstream is fdroiddata): the /-/raw/ endpoint answers
# 403-sign_in to plain curl (bot detection), while the API serves the same
# bytes anonymously, so no token is needed for this read.
MASTER_RAW="$(curl -sfL --max-time 30 \
  "https://gitlab.com/api/v4/projects/fdroid%2Ffdroiddata/repository/files/$(printf '%s' "$RECIPE_REL" | sed 's|/|%2F|g')/raw?ref=master" \
  || true)"
if [ -n "$MASTER_RAW" ]; then
  if diff -q <(normalize_recipe <<<"$MASTER_RAW") \
             <(normalize_recipe < "$FORK_CHECKOUT/$RECIPE_REL") >/dev/null; then
    say "fdroiddata master already carries this recipe content (the bot landed it): no fork push, no MR needed"
    say "watch the fdroiddata master pipeline for the build of $TAG"
    say "then close the day: scripts/check-postrelease.sh $TAG must print POST-RELEASE STATE OK (the upstream leg may WARN until the bot lands; re-run)"
    exit 0
  fi
else
  say "warning: cannot fetch fdroiddata master's recipe for the bot-first check; continuing with the normal push path"
fi

say "phase 2/3: fork push (only if local recipe commits are pending)"
BR="$(git -C "$FORK_CHECKOUT" branch --show-current)"
[ -n "$BR" ] || fail "fork checkout is on a detached HEAD; check out the recipe branch first"
# 2026-09-21 incident: the checkout sat on another app's branch (cookies-
# extractor-1.0.0) and finalize happily force-pushed this release's recipe
# onto that app's MR. The lane rule is the app PREFIX, not the exact
# version: an anti-vocale-<X.Y.Z> branch of a DIFFERENT version is the
# documented state while an MR is still open when the next version drops
# (fdroid maintainers ask for the newer bump pushed to the SAME branch;
# docs/research/2026-09-01-fdroiddata-branch-conventions.md section 4), so
# only non-anti-vocale lanes are refused. No remediation command printed:
# creating the branch here would cut it from whatever HEAD the drifted
# checkout sits on; the runbook (step 4) owns the reset-onto-upstream dance.
EXPECTED_BR="anti-vocale-${TAG#v}"
case "$BR" in
  anti-vocale-*) ;;
  *) fail "fork checkout is on branch '$BR' but this release pushes an anti-vocale-* lane (expected '$EXPECTED_BR' or the open-MR branch); see docs/release-runbook.md" ;;
esac
git -C "$FORK_CHECKOUT" fetch -q origin
LOCAL_SHA="$(git -C "$FORK_CHECKOUT" rev-parse HEAD)"
REMOTE_SHA="$(git -C "$FORK_CHECKOUT" rev-parse -q --verify "origin/$BR" || true)"
if [ -n "$REMOTE_SHA" ] && [ "$LOCAL_SHA" = "$REMOTE_SHA" ]; then
  say "fork branch $BR already pushed, nothing to do"
else
  # 2026-10-27 (v1.15.0, re-committed from v1.14.1): the Mac has NO GitLab
  # SSH key and NO token, so the push below fails after this phase already
  # did its work. Probe the credential BEFORE pushing and hand back the
  # exact bird route instead of a bare "Permission denied (publickey)".
  # Note: git@gitlab.com exits nonzero even on SUCCESS (no shell is
  # allocated); the welcome line is the real signal.
  if ! ssh -T -o BatchMode=yes -o ConnectTimeout=8 git@gitlab.com 2>&1 | grep -q "Welcome to GitLab"; then
    fail "no GitLab credentials on this host (SSH probe failed): push the lane from bird instead
  git -C $FORK_CHECKOUT bundle create /tmp/rel.bundle $BR
  scp -q /tmp/rel.bundle bird:/tmp/
  ssh bird 'cd ~/data/repo/personal/fdroid-data && git fetch -q /tmp/rel.bundle $BR:$BR && git checkout -q $BR && git push --force-with-lease origin $BR'
then re-run this script's finalize (phase 2 will see the branch as already pushed)"
  fi
  # The recipe branch is reset onto fdroid/master every release (runbook
  # Step 4), and fdroiddata SQUASH-merges MRs, so origin's tip is never an
  # ancestor of the rebuilt branch: this push is NON-FF by design and needs
  # the lease. Ordering invariant (2026-09-01 incident): the fork remote is
  # written ONLY here, after gate C proved the signed APKs exist. Two guards
  # keep the force safe:
  #  - refuse when origin's recipe carries lines this checkout lacks
  #    (a maintainer's edits, !47391-style, anywhere in the file). Directional
  #    on content, not commits: squash-merges break ancestry (an ancestor test
  #    would deadlock the next release on the already-merged old tip); new local
  #    blocks never appear as origin-side additions (the CurrentVersion fields
  #    are machine-managed and exempt)
  #  - --force-with-lease covers the fetch-to-push race (origin moving in
  #    between), the one window the content check above cannot see
  #  Same guard as sync-fdroid-mirror.sh and gate C; keep the copies aligned.
  FILTER_AWK='/^CurrentVersion(Code)?:/{next} 1'
  # capture, then grep: under pipefail the old `diff | grep -q` form could
  # NEVER fire (a real origin-side difference makes diff exit 1 and pipefail
  # surfaces that regardless of grep's match: the guard was dead code and a
  # maintainer edit would have sailed through). Capturing reads to EOF, so
  # only the grep verdict decides.
  ORIGIN_EXTRA="$(diff -u \
    <(git -C "$FORK_CHECKOUT" show "HEAD:$RECIPE_REL" | awk "$FILTER_AWK") \
    <(git -C "$FORK_CHECKOUT" show "origin/$BR:$RECIPE_REL" 2>/dev/null | awk "$FILTER_AWK"))" || true
  if grep -qE '^\+[^+]' <<<"$ORIGIN_EXTRA"; then
  # Fossil branch: the shared discriminator (scripts/fossil-guard.sh)
  GUARD_BRANCH="$BR"; GUARD_RECIPE="$RECIPE_REL" fossil_guard
      fail "origin/$BR's recipe has content this checkout lacks (maintainer edits?): reset onto it and re-run scripts/new-fdroid-version.py; pushing now would discard it"
  fi
  # FULL-TREE INVARIANT (2026-10-09, the 5e43eee2e7 incident): the branch
  # being pushed must be upstream/master + the recipe commit. GitLab creates
  # NO pipeline for the mirror's slim tree (config/metadata/srclibs only, no
  # .gitlab-ci.yml), so a slim push silently skips reproducibility
  # verification while looking successful. Refuse to push a tree without
  # the CI file.
  if ! git -C "$FORK_CHECKOUT" cat-file -e "$BR:.gitlab-ci.yml" 2>/dev/null; then
    fail "$BR carries no .gitlab-ci.yml (slim mirror tree?): a fork push without the CI file starts NO pipeline. Rebuild the branch as upstream/master + the recipe commit (runbook Step 4 + new-fdroid-version.py) and push that."
  fi
  run git -C "$FORK_CHECKOUT" push --force-with-lease origin "$BR"
  if [ "${DRY_RUN:-0}" = "1" ]; then
    say "DRY: push skipped; the pipeline state below is PRE-PUSH"
  else
    say "pushed $BR; the fdroiddata pipeline starts from this push"
  fi
fi

say "phase 3/3: fdroiddata pipeline status (filtered by this recipe SHA)"
if [ ! -f "$GL_TOKEN_READ" ]; then
  fail "read token $GL_TOKEN_READ missing (pipeline polling)"
fi
# sha-pinned poll: the recipe branch is long-lived across releases, so a
# per-branch poll would return the PREVIOUS release's pipeline (including a
# stale green "flow complete") until GitLab registers the new push
PIPE_JSON="$(curl -sS --max-time 20 \
  --header "PRIVATE-TOKEN: $(cat "$GL_TOKEN_READ")" \
  "https://gitlab.com/api/v4/projects/$GL_PROJECT/pipelines?ref=$BR&sha=$LOCAL_SHA&per_page=1")" \
  || fail "gitlab.com unreachable (pipeline poll)"
# GitLab answers an error OBJECT (not an array) on 403/404: detect it before
# jq's .[0] indexing dies with a type error that names neither token nor scope
if echo "$PIPE_JSON" | jq -e 'type == "array"' >/dev/null; then
  PL_ID="$(echo "$PIPE_JSON" | jq -r '.[0].id // empty')"
  PL_ST="$(echo "$PIPE_JSON" | jq -r '.[0].status // empty')"
  PL_URL="$(echo "$PIPE_JSON" | jq -r '.[0].web_url // empty')"
else
  fail "GitLab API error: $(echo "$PIPE_JSON" | jq -r '.message // .') (check $GL_TOKEN_READ and project access)"
fi

if [ -z "$PL_ID" ]; then
  say "no pipeline yet for $BR @ ${LOCAL_SHA:0:9} (it starts from the fork push above)"
  exit 0
fi
echo "   pipeline $PL_ID: $PL_ST"
echo "   $PL_URL"

case "$PL_ST" in
  success)
    say "pipeline green; F-Droid release flow complete (merge is the admins')"
    say "then close the day: scripts/check-postrelease.sh $TAG must print POST-RELEASE STATE OK (the upstream leg may WARN until the bot lands; re-run)"
    ;;
  running | pending | created | manual | preparing)
    say "pipeline still $PL_ST; re-run finalize later, or watch $PL_URL"
    ;;
  *)
    if [ -n "${GL_TOKEN_WRITE:-}" ] && [ -f "$GL_TOKEN_WRITE" ]; then
      if [ "${DRY_RUN:-0}" = "1" ]; then
        say "DRY: would retry pipeline $PL_ID"
      else
        RETRY_JSON="$(curl -sS --max-time 20 --request POST \
          --header "PRIVATE-TOKEN: $(cat "$GL_TOKEN_WRITE")" \
          "https://gitlab.com/api/v4/projects/$GL_PROJECT/pipelines/$PL_ID/retry")" \
          || fail "retry request failed (network)"
        echo "$RETRY_JSON" | jq -e 'has("id")' >/dev/null \
          && say "retry sent for pipeline $PL_ID; re-run finalize to watch it" \
          || fail "GitLab refused the retry: $(echo "$RETRY_JSON" | jq -r '.message // .')"
      fi
    else
      say "pipeline $PL_ST; API retry needs GL_TOKEN_WRITE (Pipeline:Update scope)"
      echo "   Retry button: $PL_URL"
      exit 1
    fi
    ;;
esac
