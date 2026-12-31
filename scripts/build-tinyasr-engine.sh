#!/usr/bin/env bash
# TASK-1408 (TinyASR 1/4): build the TinyASR engine from source for the
# three ABIs the app ships, into app/libs/tinyasr/<abi>/libtinyasr.a
# (gitignored, never committed: the same policy as libneedle.a), and
# install the pinned headers into app/src/main/cpp/include/.
#
# Upstream (https://github.com/dkaraush/tinyasr) declares zero
# dependencies and carries no build.rs, so a source build needs nothing
# beyond a pinned Rust toolchain: which is also what makes F-Droid
# compatibility possible (TASK-1383 notes), unlike the whistle engine.
# The pins below are the ones av-fable's spike measured (TASK-1383/
# 1408 notes: two builds from different paths are byte-identical per
# ABI; armv7 needs -C target-feature=+neon, the link needs -lm).
#
# Output: one static lib per ABI. CMake links it into tinyasr_jni with
# normal archive semantics (only objects our bridge calls reach),
# -Wl,--gc-sections and -Wl,--build-id=none; the reproducibility proof
# is on the .a files themselves, and this layout keeps the pin in
# exactly one place.
set -euo pipefail

# The pins. Commit + Rust version live HERE only; the CMake error text
# points at this script, CI installs this exact toolchain.
TINYASR_SHA="c2e03f26442ab2e4b9e14c3919a85eede2f86d84"
TINYASR_REPO="https://github.com/dkaraush/tinyasr"
RUST_TOOLCHAIN="1.95.0"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$ROOT/app/libs/tinyasr"
HEADER_DEST="$ROOT/app/src/main/cpp/include"
# The checkout lives OUTSIDE the repo on purpose: the upstream tree and
# its model packs must never enter ours (TASK-1408 mandate).
CACHE_DIR="${TINYASR_CACHE_DIR:-$HOME/.cache/av-tinyasr}"
SRC_DIR="${TINYASR_SRC:-$CACHE_DIR/src}"

# <rust-target>:<abi-dir>:<ndk-api26-clang-wrapper>
# (first entry on its own line so CI can extract the rust targets with a
# column-0 grep; the script never relies on that, it uses $TARGETS as-is)
TARGETS="
aarch64-linux-android:arm64-v8a:aarch64-linux-android26
armv7-linux-androideabi:armeabi-v7a:armv7a-linux-androideabi26
x86_64-linux-android:x86_64:x86_64-linux-android26"

# Per-header sha256 pins at $TINYASR_SHA, so a moved upstream header
# cannot silently redefine the bridge contract (the needle.h precedent).
HEADER_SHA256="56637eb7785bbe79e38f97dc445ff47773f4f24ae1aa18bf379d1aec177962d5  tinyasr.h
ec9f63396528f6cdd334b81620dc48c1bb9c0f6d0d1329cf3667b066a64d719b  tinylid.h"

die() { echo "build-tinyasr-engine: $*" >&2; exit 1; }

# --- Rust toolchain -----------------------------------------------------
# Missing toolchain or target: exit telling the user the command to run,
# never silently falling back to another version (the bytes we ship are
# pinned to this one).
if ! rustup run "$RUST_TOOLCHAIN" cargo --version >/dev/null 2>&1; then
  die "Rust $RUST_TOOLCHAIN not installed. Run:
  rustup toolchain install $RUST_TOOLCHAIN --profile minimal
  rustup target add --toolchain $RUST_TOOLCHAIN aarch64-linux-android armv7-linux-androideabi x86_64-linux-android"
fi
MISSING_TARGETS=""
for line in $TARGETS; do
  tgt="${line%%:*}"
  if ! rustup target list --toolchain "$RUST_TOOLCHAIN" --installed \
      | grep -qx "$tgt"; then
    MISSING_TARGETS="$MISSING_TARGETS $tgt"
  fi
done
if [ -n "$MISSING_TARGETS" ]; then
  die "Rust $RUST_TOOLCHAIN lacks Android targets:$MISSING_TARGETS. Run:
  rustup target add --toolchain $RUST_TOOLCHAIN$MISSING_TARGETS"
fi

# --- NDK (clang wrappers for the api-26 link) ----------------------------
# EXACT version only, no glob fallback: the .a bytes are pinned to the
# NDK the gradle build uses (app/build.gradle.kts ndkVersion); "first
# dir matching 27.*" would let a second installed r27 silently change
# them. ANDROID_NDK_HOME stays as the explicit override.
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
NDK="${ANDROID_NDK_HOME:-$SDK/ndk/27.0.12077973}"
if [ ! -d "$NDK" ]; then
  die "Android NDK 27.0.12077973 not found at $NDK. Run:
  sdkmanager \"ndk;27.0.12077973\"  (or set ANDROID_NDK_HOME)"
fi
NDK_BIN="$(echo "$NDK"/toolchains/llvm/prebuilt/*/bin)"
[ -d "$NDK_BIN" ] || die "no llvm toolchain dir under $NDK"
export PATH="$NDK_BIN:$PATH"

# --- Source checkout, pinned commit --------------------------------------
if [ ! -d "$SRC_DIR/.git" ]; then
  mkdir -p "$(dirname "$SRC_DIR")"
  git clone --quiet "$TINYASR_REPO" "$SRC_DIR"
fi
if ! git -C "$SRC_DIR" cat-file -e "${TINYASR_SHA}^{commit}" 2>/dev/null; then
  git -C "$SRC_DIR" fetch --quiet origin "+refs/heads/*:refs/remotes/origin/*" || true
  git -C "$SRC_DIR" cat-file -e "${TINYASR_SHA}^{commit}" 2>/dev/null \
    || die "commit $TINYASR_SHA not reachable in $SRC_DIR. Run:
  rm -rf $SRC_DIR   # then re-run this script for a fresh clone"
fi

# --- Build ---------------------------------------------------------------
BUILD_DIR="$CACHE_DIR/build"
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR"
git -C "$SRC_DIR" archive "$TINYASR_SHA" Cargo.toml src include | tar -x -C "$BUILD_DIR"

# The cargo target dir lives OUTSIDE the wiped extraction dir: an
# unchanged pin then reuses cargo's incremental state across runs (the
# nightly would otherwise cold-rebuild all three ABIs every night). The
# outputs are content-addressed, so the byte-identity proof is unaffected.
export CARGO_TARGET_DIR="$CACHE_DIR/target"

for line in $TARGETS; do
  IFS=: read -r tgt abi clang <<<"$line"
  flags=""
  # Upstream armv7 NEON assembly does not assemble under the target's
  # default feature set (measured in the TASK-1383 spike: 351 errors);
  # +neon is the fix av-fable shipped and reproduced.
  [ "$abi" = armeabi-v7a ] && flags="-C target-feature=+neon"
  # The TARGETS table is the single list: the linker env name derives
  # from the rust target (dashes to underscores), the wrapper from the
  # table's third field.
  linker_var="CARGO_TARGET_$(echo "$tgt" | tr '[:lower:]-' '[:upper:]_')_LINKER"
  export "$linker_var=$NDK_BIN/$clang-clang"
  ( cd "$BUILD_DIR" \
    && RUSTFLAGS="$flags" nice -n 15 rustup run "$RUST_TOOLCHAIN" cargo build \
        --release --lib --features c-api --target "$tgt" -j 4 --offline )
  mkdir -p "$DEST/$abi"
  cp "$CARGO_TARGET_DIR/$tgt/release/libtinyasr.a" "$DEST/$abi/"
done

# --- Pinned headers -------------------------------------------------------
mkdir -p "$HEADER_DEST"
for name in tinyasr.h tinylid.h; do
  cp "$BUILD_DIR/include/$name" "$HEADER_DEST/$name"
done
echo "$HEADER_SHA256" | (cd "$HEADER_DEST" && shasum -a 256 -c -)

# --- Report ---------------------------------------------------------------
echo "Pins: tinyasr $TINYASR_SHA / rustc $RUST_TOOLCHAIN / $NDK"
( cd "$DEST" && shasum -a 256 */libtinyasr.a && wc -c */libtinyasr.a )
echo "Done. app/libs/tinyasr/<abi>/libtinyasr.a + cpp/include headers installed."
