#!/usr/bin/env bash
# Release preflight: run BEFORE tagging and BEFORE every dispatch of the release
# workflow. Encodes every failure mode of the v1.10.0 release day (see
# docs/release-runbook.md and TASK-335). Exit code 0 = safe to proceed.
#
# Usage:
#   scripts/release-preflight.sh                 # full check (network: yes)
#   scripts/release-preflight.sh --tag v1.10.0   # also verify the fork recipe vs tag
#   scripts/release-preflight.sh --tag v1.12.0 --commit <sha>
#         BUILD-FIRST: the tag does not exist yet; check the recipe against
#         the bump commit instead (TASK-446 order: tag is born at publish)
#   scripts/release-preflight.sh --offline       # skip gh/api/curl checks
#   scripts/release-preflight.sh --skip-ci-check # skip ONLY check 9 (a side
#         branch has no CI push run); warns that the verdict was NOT checked
#
# Checks (each prints OK or FAIL; any FAIL exits non-zero at the end):
#  1. versionName/versionCode consistent; per-ABI codes = base*10+{the ABI
#     set from the gradle abiCode when-map, the single owner};
#     the per-ABI derivation carries NO `?: N` fallback literal (TASK-683.2:
#     it reads defaultConfig.versionCode and fails the build on null).
#  2. Latest release-notes section per locale is within the Play 500-char limit
#     (the extractor fails loudly on over-length, so this also fails the build).
#  3. fastlane changelogs/<base>.txt exist for en-US and it-IT, within 500 chars.
#  4. app/libs/sherpa-onnx.aar version equals scripts/fetch-sherpa-aar.sh version.
#  5. Fork recipe: newest Builds entry commit == tag commit, its
#     versionCodes == base*10+{the gradle ABI set} (order-insensitive),
#     CurrentVersionCode == base*10+{the max ABI code}.
#  6. Fork recipe sherpa srclib pin == the k2-fsa/sherpa-onnx tag commit that
#     matches the AAR version (a stale pin ships the F-Droid build with native
#     bugs the GitHub build already fixed).
#  7. On a non-main branch (the micro-release cut): the workflow file AT THIS
#     TREE carries the release-gate markers. A side-branch cut executes the
#     workflow frozen at the branch point, so gate commits left on main
#     silently do not apply to the release-event run (TASK-683.5).
#  8. The production environment's deployment-branch policy admits the refs
#     this release flow uses (current branch + main); the v1.13.2 incident
#     burned a full runner cycle before the policy rejected release/* at the
#     gate (TASK-683.4). Online only.
#  9. The commit being tagged has a green CI (ci.yml) run (the v1.18.2
#     lesson: a tag cut over a red base burns a full release cycle). Online
#     only; --offline and --skip-ci-check skip.
set -uo pipefail

REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)"
FORK_DIR="${FORK_DATA_DIR:-$HOME/data/repo/personal/fdroid-data}"
# The recipe branch is whatever the fork checkout is on (the runbook
# Prerequisites mandate that); the literal here went stale after the branch
# moved off anti-vocale-1.8.2 and silently aimed these checks at a dead
# branch (found exercising the v1.11.1 preflight). Same convention as
# release-fdroid-references.sh and verify-github-workflow-before-recipe-push.sh.
FORK_BRANCH="$(git -C "$FORK_DIR" branch --show-current 2>/dev/null)"
RECIPE_REL="metadata/com.antivocale.app.yml"
OFFLINE=0
SKIP_CI=0
TAG=""
COMMIT=""

failures=0
ok()   { echo "OK   $*"; }
fail() { echo "FAIL $*"; failures=$((failures+1)); }
warn() { echo "WARN $*"; }

while [ $# -gt 0 ]; do
  case "$1" in
    --offline) OFFLINE=1 ;;
    --skip-ci-check) SKIP_CI=1 ;;
    --tag) shift; TAG="${1:-}" ;;
    --commit) shift; COMMIT="${1:-}" ;;
    *) echo "unknown arg: $1" >&2; exit 2 ;;
  esac
  shift
done
[ -n "$TAG" ] || TAG="$(git -C "$REPO_DIR" describe --tags --abbrev=0 2>/dev/null || true)"

# --- 1. Version consistency -------------------------------------------------
gradle="$REPO_DIR/app/build.gradle.kts"
base=$(grep -m1 'versionCode = ' "$gradle" | grep -oE '[0-9]+')
vname=$(grep -m1 'versionName = ' "$gradle" | grep -oE '"[^"]+"' | tr -d '"')
[ -n "$base" ] && [ -n "$vname" ] || { fail "could not read versionName/versionCode from app/build.gradle.kts"; exit 1; }
ok "version $vname (base code $base)"
# A fallback literal is a second source of the base code (44-vs-46 drift, TASK-683.2);
# the greps run against CODE lines only (line and block comments stripped), so a
# comment quoting the old idiom neither trips the ban nor satisfies the guard; the
# guard grep pins the derivation's shape: rename either and update these WITH it.
gradle_code=$(awk '
  {
    line = $0
    # inline block comments, one span at a time (no greedy over-strip)
    while (match(line, /\/\*[^*]*\*\//)) {
      line = substr(line, 1, RSTART - 1) substr(line, RSTART + RLENGTH)
    }
    if (match(line, /^[[:space:]]*\/\*/)) { inblock = 1; next }
    if (inblock) {
      if (match(line, /\*\//)) { inblock = 0; line = substr(line, RSTART + RLENGTH) }
      else next
    }
    sub(/(^|[^:])\/\/.*$/, "", line)
  }
  line !~ /^[[:space:]]*(\/\*|\*|\*\/)/ && line != ""' "$gradle")
if grep -q 'defaultConfig.versionCode ?:' <<<"$gradle_code"; then
  fail "per-ABI versionCode carries a '?: N' fallback literal: remove it so the derivation cannot guess a stale base (TASK-683.2)"
elif ! grep -q 'requireNotNull(defaultConfig.versionCode' <<<"$gradle_code" || ! grep -q 'baseVersionCode \* 10' <<<"$gradle_code"; then
  fail "per-ABI derivation lost the requireNotNull(defaultConfig.versionCode) guard or its use (baseVersionCode * 10): a null base would fail opaquely or a stale literal could return (TASK-683.2)"
else
  ok "per-ABI codes derive from defaultConfig.versionCode (guard present, no fallback literal)"
fi

# --- 2. Play release notes within the extractor cap (fail-loud, 490) ----------
# Review finding (2026-12-11 code-review, important): the snapshot skip
# belongs to the pre-push gate only. Here it would let a pre-bump tree
# (versionName still -SNAPSHOT, next notes not yet written) pass check 2
# and defer the failure to the release CI event.
if python3 "$REPO_DIR/scripts/extract-release-notes.py" --output-dir /tmp/preflight-whatsnew >/dev/null 2>/tmp/preflight-notes.err; then
  for loc in en-US it-IT; do
    f="/tmp/preflight-whatsnew/whatsnew-$loc"
    [ -f "$f" ] && ok "notes $loc: $(python3 -c "print(len(open('$f').read()))") chars (<=490)" \
      || fail "notes $loc: file missing"
  done
else
  fail "release notes extraction: $(tail -1 /tmp/preflight-notes.err)"
fi

# --- 3. fastlane changelogs ---------------------------------------------------
# every locale dir with a changelogs/ tree, not just en-US/it-IT: F-Droid
# truncates at 500 for ALL of them, and 1.14.0 shipped 16 over-length files
# that a two-locale check never saw (2026-10-09, caught by the prepare dry-run)
for f in "$REPO_DIR"/fastlane/metadata/android/*/changelogs/"$base.txt"; do
  loc="$(basename "$(dirname "$(dirname "$f")")")"
  if [ -f "$f" ]; then
    n=$(python3 -c "print(len(open('$f').read()))")
    [ "$n" -le 500 ] && ok "fastlane $loc/$base.txt: $n chars" \
      || fail "fastlane $loc/$base.txt is $n chars (F-Droid truncates at 500)"
  else
    fail "fastlane $loc/changelogs/$base.txt missing"
  fi
done

# --- 4. AAR version matches the fetch script ---------------------------------
aar_ver=$(grep -m1 -oE 'SHERPA_ONNX_VERSION="[0-9.]+"' "$REPO_DIR/scripts/fetch-sherpa-aar.sh" | grep -oE '[0-9.]+')
# The AAR does not carry a version string; check size-vs-known-jar is unreliable, so
# verify the sha against the upstream release asset when online, else trust the fetch script.
if [ "$OFFLINE" -eq 0 ] && [ -n "$aar_ver" ]; then
  expected_size=$(curl -sIL "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$aar_ver/sherpa-onnx-$aar_ver.aar" | grep -i '^content-length' | tail -1 | tr -dc '0-9')
  # GNU stat first, BSD (macOS) fallback: b75a583e's portability pair (TASK-694).
  local_size=$(stat -c%s "$REPO_DIR/app/libs/sherpa-onnx.aar" 2>/dev/null || stat -f%z "$REPO_DIR/app/libs/sherpa-onnx.aar" 2>/dev/null || echo 0)
  [ -n "$expected_size" ] && [ "$expected_size" = "$local_size" ] \
    && ok "sherpa AAR on disk matches upstream v$aar_ver (size $local_size)" \
    || fail "app/libs/sherpa-onnx.aar (size $local_size) differs from upstream v$aar_ver (size ${expected_size:-unknown}): re-run scripts/fetch-sherpa-aar.sh"
else
  ok "sherpa AAR fetch-script version: v$aar_ver (offline: size check skipped)"
fi

# --- 5 & 6. Fork recipe (needs --tag context; skipped offline) ---------------
if [ "$OFFLINE" -eq 0 ] && [ -n "$TAG" ]; then
  recipe="$FORK_DIR/$RECIPE_REL"
  if [ -f "$recipe" ]; then
    # Read the LOCAL recipe: under the ordering invariant (runbook Step 4/6)
    # the fork remote intentionally lags until finalize, so origin's copy is
    # stale by design at dispatch time and must not be checked or coached
    # here (the old origin-preferred read + "push the recipe BEFORE
    # dispatching" fail message prescribed exactly the banned mid-flow push).
    # BUILD-FIRST (--commit): the tag does not exist yet; the bump commit IS
    # the recipe target by construction.
    if [ -n "$COMMIT" ]; then
      tag_commit="$COMMIT"
    else
      tag_commit=$(git -C "$REPO_DIR" rev-parse "$TAG^{commit}" 2>/dev/null) || tag_commit=$(git ls-remote "https://github.com/RisorseArtificiali/anti-vocale" "refs/tags/$TAG" 2>/dev/null | awk '{print $1}')
    fi
    newest_commit=$(awk '/^[[:space:]]+commit:/{c=$2} END{print c}' "$recipe")
    [ "$newest_commit" = "$tag_commit" ] && ok "recipe newest entry commit == $TAG (local; origin catches up at finalize)" \
      || fail "recipe newest commit $newest_commit != tag $TAG ($tag_commit): run Step 4 (new-fdroid-version.py) locally before dispatching; the fork is pushed only at finalize"
    # The ABI set comes from the app's own gradle when-map (the single owner,
    # TASK-525): this gate, the generator, and check-fdroid-release.sh all
    # derive it there, so an app-side ABI change fails loudly everywhere
    # instead of drifting through a stale {1,2,4} copy.
    abi_map=$(sed -n '/val abiCode = when/,/else -> 0/p' "$REPO_DIR/app/build.gradle.kts" | grep -oE '"[^"]+" -> [0-9]+' || true)
    [ -n "$abi_map" ] || fail "cannot parse the abiCode when-map from app/build.gradle.kts (the vercode single owner)"
    abi_codes=$(awk -F' -> ' '{print $2}' <<<"$abi_map")
    # tr -d: BSD wc (macOS) pads the count; GNU wc (bird) does not
    abi_count=$(wc -l <<<"$abi_map" | tr -d "[:space:]")
    max_abi=0
    for c in $abi_codes; do
      if [ "$c" -gt "$max_abi" ]; then max_abi=$c; fi
    done
    # Order-insensitive compare on both sides: the recipe lists blocks in
    # file order, the when-map in declaration order, and a no-op reordering
    # of either must not red a valid recipe (gate C and the generator already
    # compare per-code/sorted).
    newest_codes=$(awk '/^[[:space:]]+versionCode:/{print $2}' "$recipe" | tail -"$abi_count" | sort -n | tr '\n' ' ')
    expected_codes=$(for c in $abi_codes; do echo $((base*10+c)); done | sort -n | tr '\n' ' ')
    [ "$newest_codes" = "$expected_codes" ] && ok "recipe vercodes: $newest_codes" \
      || fail "recipe newest vercodes '$newest_codes' != expected '$expected_codes'"
    cvc=$(awk '/^CurrentVersionCode:/{print $2}' "$recipe")
    [ "$cvc" = "$((base*10+max_abi))" ] && ok "CurrentVersionCode $cvc == max (base*10+$max_abi)" \
      || fail "CurrentVersionCode is $cvc, expected $((base*10+max_abi))"
    pin=$(awk '/^[[:space:]]+- sherpa_onnx@/{print $2}' "$recipe" | tail -1 | sed 's/sherpa_onnx@//')
    [ -n "$pin" ] || fail "could not read sherpa_onnx srclib pin from the recipe"
    if [ -n "$aar_ver" ] && [ -n "$pin" ]; then
      want_pin=$(gh api "repos/k2-fsa/sherpa-onnx/git/ref/tags/v$aar_ver" --jq '.object.sha' 2>/dev/null)
      # annotated tags: peel to commit
      want_commit=$(gh api "repos/k2-fsa/sherpa-onnx/tags" --jq ".[] | select(.name==\"v$aar_ver\") | .commit.sha" 2>/dev/null)
      want="${want_commit:-$want_pin}"
      [ -n "$want" ] && [ "$pin" = "$want" ] && ok "recipe sherpa srclib pin == v$aar_ver tag commit" \
        || fail "recipe sherpa srclib pin $pin != v$aar_ver commit ${want:-unknown}: F-Droid would build with a different native stack than the shipped AAR"
    fi
  else
    fail "fork recipe not found at $recipe (set FORK_DATA_DIR if the fork lives elsewhere)"
  fi
fi

# --- 7. Workflow gate markers present at this tree (TASK-683.5) -------------
branch="$(git -C "$REPO_DIR" branch --show-current 2>/dev/null)"
workflow="$REPO_DIR/.github/workflows/android-release.yml"
if [ -n "$branch" ] && [ "$branch" != "main" ]; then
  # Fixed-string greps against the exact needs lines the gates live in; if the
  # workflow's needs wiring is ever renamed, update these markers WITH it.
  grep -qF 'needs: [test, build]' "$workflow" \
    && grep -qF 'needs: [test, build, reproducible-fdroid, publish-play-store]' "$workflow" \
    && ok "workflow gate markers present on $branch" \
    || fail "$branch does not carry the release gates (sanity needs, publish needs test): a micro cut executes the workflow frozen at the branch point, so cherry-pick the gate commits (TASK-641, TASK-683.6) onto $branch before dispatching"
else
  ok "workflow gates: on main (or detached HEAD); branch-point check not applicable"
fi

# --- 8. Production deployment-branch policy admits the release refs (683.4) --
if [ "$OFFLINE" -eq 0 ]; then
  policy_file=$(mktemp)
  if gh api "repos/RisorseArtificiali/anti-vocale/environments/production/deployment-branch-policies" \
      --jq '.branch_policies[].name' >"$policy_file" 2>/dev/null && [ -s "$policy_file" ]; then
    ref_admitted() {
      local ref="$1" pat
      while IFS= read -r pat; do
        # shellcheck disable=SC2254  # deliberate glob match on the policy pattern
        case "$ref" in $pat) return 0 ;; esac
      done <"$policy_file"
      return 1
    }
    if ref_admitted main; then
      ok "deployment-branch policy admits main; patterns: $(tr '\n' ' ' <"$policy_file")"
    else
      fail "deployment-branch policy does not admit main; patterns: $(tr '\n' ' ' <"$policy_file") (query: gh api repos/RisorseArtificiali/anti-vocale/environments/production/deployment-branch-policies)"
    fi
    # The v1.13.2 incident (2026-09-26): the release event fires on the
    # release/* branch and the policy only had main + v*, so the whole run
    # died at the gate AFTER build+tests. Check the branch this tree sits on.
    if [ -n "$branch" ] && [ "$branch" != "main" ]; then
      if ref_admitted "$branch"; then
        ok "deployment-branch policy admits $branch"
      else
        fail "deployment-branch policy does not admit '$branch' (patterns: $(tr '\n' ' ' <"$policy_file")); the release-event run would be rejected at the production gate. Amend: gh api -X POST repos/RisorseArtificiali/anti-vocale/environments/production/deployment-branch-policies -f name='<pattern>'"
      fi
    fi
  else
    fail "cannot read the production deployment-branch policies (gh api repos/RisorseArtificiali/anti-vocale/environments/production/deployment-branch-policies); the v1.13.2 failure class is unverifiable"
  fi
  rm -f "$policy_file"
else
  ok "deployment-branch policy: skipped (offline)"
fi

# --- 9. CI green on the commit being tagged (the v1.18.2 lesson, 2026-12-09) -
# The release commit 9fe94be7 was cut while its own CI run was red (a network
# blip on the base had masked the state), and the release-event run burned a
# full cycle on that. A tag must not leave from a commit whose newest CI
# verdict is red or still unknown; --offline and --skip-ci-check skip this check.
if [ "$SKIP_CI" -eq 1 ]; then
  warn "CI verdict NOT checked (--skip-ci-check): nothing here says the tagged commit is green"
elif [ "$OFFLINE" -eq 0 ]; then
  ref="${COMMIT:-$(git -C "$REPO_DIR" rev-parse HEAD)}"
  # gh run list --commit silently returns nothing for shas it should match
  # (TASK-1147's watcher quirk): list recent runs of the workflow and match
  # headSha here instead. The ref rides $ENV so the jq program stays
  # single-quoted (gh's embedded gojq honors $ENV). Tool failure and empty
  # result are distinct verdicts: a gh auth blip must not coach "push the
  # commit" for a commit that is pushed.
  if newest=$(REF="$ref" gh run list -R RisorseArtificiali/anti-vocale \
      --workflow ci.yml --event push --limit 100 \
      --json databaseId,headSha,status,conclusion \
      --jq 'map(select(.headSha == $ENV.REF)) | max_by(.databaseId) | if . then "\(.databaseId)|\(.status)|\(.conclusion // "-")" else "" end' 2>/dev/null); then
    if [ -z "$newest" ]; then
      if [ -n "$branch" ] && [ "$branch" != "main" ]; then
        fail "no CI run for ${ref:0:8} on side branch '$branch' (only a push to main counts, and a release dispatch creates no CI run): run the local battery and pass --skip-ci-check to release-preflight.sh, which skips only this check (release-fdroid-references.sh prepare and release-create.sh do not forward it)"
      else
        fail "no CI run for ${ref:0:8}: push the commit and let CI finish before tagging (or --offline to skip this check)"
      fi
    else
      IFS='|' read -r r_id r_status r_concl <<<"$newest"
      if [ "$r_status" != "completed" ]; then
        fail "CI run $r_id for ${ref:0:8} is $r_status: wait for it before tagging (or --offline)"
      elif [ "$r_concl" = "success" ]; then
        ok "CI run $r_id green on ${ref:0:8}"
      else
        fail "newest CI run $r_id for ${ref:0:8} is $r_concl: triage it before tagging (scripts/ci-triage.sh, or --offline to skip)"
      fi
    fi
  else
    fail "cannot query CI runs for ${ref:0:8} (gh run list failed: auth/network?); --offline skips this check"
  fi
fi

echo
skipped=""
[ "$SKIP_CI" -eq 1 ] && skipped=", CI verdict NOT checked"
if [ "$failures" -eq 0 ]; then
  echo "PREFLIGHT PASS ($TAG)$skipped"
  echo "Reminders: never 'gh release upload --clobber' canonical asset names;"
  echo "dispatch with -f tag only rebuilds references; Play rejects a re-upload"
  echo "of an already-uploaded versionCode (fix notes in console instead)."
else
  echo "PREFLIGHT FAIL: $failures check(s) failed ($TAG)$skipped"
fi
exit "$([ "$failures" -eq 0 ] && echo 0 || echo 1)"
