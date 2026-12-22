#!/usr/bin/env bash
# Cohere runner artifact guard (TASK-1228): assert whether a built artifact
# carries the two omni_runner binaries in its arm64 slice.
#
# The Cohere Transcribe catalog entry HIDES itself at runtime when
# libomni_runner.so is absent (BuiltInBackendIds.hiddenOnThisBuild), so a
# build whose environment never ran scripts/fetch-omni-runner.sh stays
# green while silently shipping no Cohere card; that is how the lane
# stayed hidden through v1.19.0 and v1.19.1 (found 2026-12-22). Wired
# after the
# playStore AAB build in android-release.yml and after the nightly APK
# staging in nightly.yml, this turns that silence into a red build.
# --expect-absent inverts the check for the fdroid channel, which
# deliberately ships no runner (the F-Droid recipe builds from source and
# cannot package a prebuilt exec; the entry hides there by design), so a
# reordered fetch that leaks the binaries into an fdroid artifact fails
# the build instead of silently changing what that channel ships.
#
# Usage: scripts/check-omni-runner.sh [--expect-absent] <artifact>
#   artifact: an APK (lib/arm64-v8a/...) or an AAB (base/lib/arm64-v8a/...)
# Exit 0 the artifact matches the expectation; 1 it does not; 2 usage/tool
# failure.

set -euo pipefail

EXPECT_ABSENT=0
if [ "${1:-}" = "--expect-absent" ]; then
  EXPECT_ABSENT=1
  shift
fi
ARTIFACT="${1:-}"

[ -n "$ARTIFACT" ] && [ -f "$ARTIFACT" ] || { echo "usage: $0 [--expect-absent] <app.apk|app.aab>" >&2; exit 2; }
command -v unzip >/dev/null 2>&1 || { echo "FAIL: unzip not found in PATH" >&2; exit 2; }

# The fetch script installs BOTH files and the runner execs with dawn on
# its LD_LIBRARY_PATH, so an artifact carrying one without the other ships
# a visible entry that fails on first use; guard the pair, not just the
# file the hide predicate reads. Names live once, plain; the grep pattern
# below derives from them.
RUNNER_NAME="libomni_runner.so"
DAWN_NAME="libwebgpu_dawn.so"

# A failed listing is a tool failure (exit 2), not a verdict: set -e would
# otherwise abort with unzip's own code and break the documented contract.
LISTING="$(unzip -l "$ARTIFACT")" || {
  echo "FAIL: unzip -l failed on $ARTIFACT (corrupt or not a zip)" >&2
  exit 2
}

# APKs list lib/<abi>/... and AABs base/lib/<abi>/...; anchoring on a
# slash before the abi directory plus the path end matches both layouts
# (and nothing else: a bare space anchor would miss both, since the char
# before arm64-v8a is always the directory slash).
entry_line() { grep -E "/arm64-v8a/${1//./\\.}\$" <<<"$LISTING" || true; }
RUNNER_LINE="$(entry_line "$RUNNER_NAME")"
DAWN_LINE="$(entry_line "$DAWN_NAME")"

NAME="$(basename "$ARTIFACT")"

if [ "$EXPECT_ABSENT" -eq 1 ]; then
  if [ -n "$RUNNER_LINE" ] || [ -n "$DAWN_LINE" ]; then
    echo "FAIL: $NAME carries Cohere runner binaries, but this channel ships none" >&2
    echo "      (fdroid builds from source; a prebuilt exec cannot ride it)." >&2
    echo "      An omni fetch ran before an fdroid assemble it must not precede;" >&2
    echo "      check the step order in android-release.yml (TASK-1228)." >&2
    exit 1
  fi
  echo "OK: $NAME carries no Cohere runner binaries (expect-absent)"
  exit 0
fi

describe() {
  if [ -n "$2" ]; then
    echo "OK: $NAME carries arm64-v8a/$1 ($(awk '{print $1}' <<<"$2") bytes)"
  else
    echo "missing: arm64-v8a/$1" >&2
    return 1
  fi
}

MISSING=0
describe "$RUNNER_NAME" "$RUNNER_LINE" || MISSING=1
describe "$DAWN_NAME" "$DAWN_LINE" || MISSING=1

if [ "$MISSING" -ne 0 ]; then
  echo "FAIL: $NAME is missing the Cohere runner binaries. The catalog entry" >&2
  echo "      hides itself without libomni_runner.so, so shipping this artifact" >&2
  echo "      would silently drop Cohere Transcribe (the TASK-1228 two-release" >&2
  echo "      silent hide). Remediation: run ./scripts/fetch-omni-runner.sh" >&2
  echo "      before the playStore build, rebuild, and re-run this guard." >&2
  exit 1
fi
exit 0
