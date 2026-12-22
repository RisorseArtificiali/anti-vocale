#!/usr/bin/env bash
# Fetch the omni_runner exec binaries into app/src/main/jniLibs/arm64-v8a/.
#
# The runner executes the Cohere speech2text .litertlm bundles (TASK-1161,
# the LiteRT-LM v0.19.0 lane; the Kotlin Speech2TextSession API is not in a
# release yet). Packaging a binary as lib*.so inside the APK is what makes
# it executable: app data dirs are noexec, nativeLibraryDir is not. The two
# files are NOT committed (~26MB compressed in the APK); they land in
# main jniLibs, which packages into every build type and flavor
# assembled AFTER this script runs (TASK-1163 decision (a)). CI runs the
# fetch on the playStore lanes only (the Release AAB job and the nightly)
# and guards those artifacts with scripts/check-omni-runner.sh
# (TASK-1228); the fdroid lane deliberately never fetches (its recipe
# builds from source), so the entry stays hidden on that channel. The
# entry HIDES itself on builds without the binary
# (BuiltInBackendIds.hiddenOnThisBuild), so a fresh clone without this
# fetch still builds and runs everything else.
#
# Sources (both pinned by SHA-256):
#   libomni_runner.so    the Build omni_runner workflow on our LiteRT-LM
#                        fork, 16KB-aligned for targetSdk 36
#   libwebgpu_dawn.so    the LiteRT-LM repo's prebuilt/android_arm64 LFS
#                        file at the same commit

set -euo pipefail

RUNNER_RELEASE="omni-runner-v0.19.0"
RUNNER_SHA256="e0ffd0af9dbd9c2d1b3b372b3b515c1ca0f1602c6292f5cec46d204e45156e90"
DAWN_SHA256="bfaa7e59f07cc6b828262830832c8a9703db1b045346944c48b00af4a7290bb9"
BASE_URL="https://github.com/RisorseArtificiali/LiteRT-LM/releases/download/${RUNNER_RELEASE}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
TARGET_DIR="$PROJECT_DIR/app/src/main/jniLibs/arm64-v8a"

fetch() {
    local name="$1"
    local sha="$2"
    local target="$TARGET_DIR/$name"
    if [ -f "$target" ] && echo "$sha  $target" | shasum -a 256 -c - > /dev/null 2>&1; then
        echo "$name already in place and pinned ($(wc -c < "$target" | tr -d " ") bytes)"
        return
    fi
    mkdir -p "$TARGET_DIR"
    # Same-dir temp so the install is an atomic rename, not a cross-device
    # copy (the fetch-whistle-engine.sh pattern).
    local tmp; tmp="$(mktemp "$TARGET_DIR/$name.tmp.XXXXXX")"
    echo "Fetching $name..."
    curl -fL --retry 3 -o "$tmp" "$BASE_URL/$name"
    echo "$sha  $tmp" | shasum -a 256 -c - > /dev/null
    chmod +x "$tmp"
    mv "$tmp" "$target"
    echo "Installed $target ($(wc -c < "$target" | tr -d " ") bytes)"
}

fetch libomni_runner.so "$RUNNER_SHA256"
fetch libwebgpu_dawn.so "$DAWN_SHA256"
