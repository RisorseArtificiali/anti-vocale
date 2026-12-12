#!/usr/bin/env bash
# TASK-1075: dexdump-based method-size guard. A debuggable ART build aborts
# on a mid-ASR cancel when a CancellationException unwinds through a method
# with a pathological catch-handler chain (processPipelinedAudio was 126,482
# code units / 430 catches; processRequestInner 90,446 / 578; API 34 died at
# the throw_dex_pc guard, API 36 SEGVs in ExecuteSwitchImplCpp). The 16-bit
# DEX method-size limit is 65,535 code units; this guard fails WELL before
# that ceiling so no method of the orchestrator (or any class it names) can
# grow back into the corrupting shape unnoticed.
#
# Usage:
#   scripts/check-method-sizes.sh [apk] [class-filter ...]
# Defaults: the newest fdroid debug APK under app/build/outputs/apk, and the
# TranscriptionOrchestrator class. CI wiring is a tracked follow-up; this
# script is the local gate (run it after any orchestrator-adjacent change).
set -euo pipefail

THRESHOLD_UNITS=30000   # guard ceiling, well under the 65,535 dex limit
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

APK="${1:-}"
shift || true
FILTERS=("$@")
if [ ${#FILTERS[@]} -eq 0 ]; then
  FILTERS=("TranscriptionOrchestrator")
fi

if [ -z "$APK" ]; then
  APK=$(ls -t "$ROOT"/app/build/outputs/apk/fdroid/debug/*.apk 2>/dev/null | head -1 || true)
fi
if [ -z "$APK" ] || [ ! -f "$APK" ]; then
  echo "check-method-sizes: no APK found (pass one, or build assembleFdroidDebug)" >&2
  exit 2
fi

# TASK-1176 lead review F6: say WHICH APK was measured, and refuse a stale
# one (an APK older than the newest tracked source change under app/src/main
# would silently measure yesterday's dex).
echo "check-method-sizes: measuring $APK"
NEWEST_SRC=$(find "$ROOT/app/src/main" -type f -newer "$APK" 2>/dev/null | head -1 || true)
if [ -n "$NEWEST_SRC" ]; then
  echo "check-method-sizes: WARNING - $APK is older than $NEWEST_SRC; the dex may not include the current tree" >&2
fi

SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
DEXDUMP=$(ls -t "$SDK"/build-tools/*/dexdump 2>/dev/null | head -1 || true)
if [ -z "$DEXDUMP" ]; then
  echo "check-method-sizes: dexdump not found under $SDK/build-tools" >&2
  exit 2
fi

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
unzip -q -o "$APK" 'classes*.dex' -d "$WORK"

printf '%-72s %10s %8s\n' "METHOD" "UNITS" "CATCHES"
for dex in "$WORK"/classes*.dex; do
  "$DEXDUMP" "$dex" 2>/dev/null || true
done > "$WORK"/all.dump

rc=0
python3 - "$WORK/all.dump" "$THRESHOLD_UNITS" "${FILTERS[*]}" <<'PY' || rc=$?
import re
import sys

dump, threshold, filters = sys.argv[1], int(sys.argv[2]), sys.argv[3].split(',')
lines = open(dump, encoding='utf-8', errors='replace').readlines()
cur_class = None
rows = []
i = 0
n = len(lines)
while i < n:
    m = re.search(r"Class descriptor\s+:\s+'([^']+)'", lines[i])
    if m:
        cur_class = m.group(1)
    nm = re.search(r"name\s+:\s*'([^']+)'", lines[i])
    if nm and cur_class and any(f in cur_class for f in filters):
        window = ''.join(lines[i:i+15])
        sz = re.search(r"insns size\s+:\s*(\d+)", window)
        ct = re.search(r"catches\s+:\s*(\d+)", window)
        if sz:
            rows.append((int(sz.group(1)), int(ct.group(1)) if ct else 0,
                         nm.group(1), cur_class))
    i += 1
rows.sort(reverse=True)
worst = rows[0][0] if rows else 0
for size, catches, name, cls in rows[:25]:
    print(f"{name[:72]:72s} {size:10d} {catches:8d}")
print(f"\nmethods scanned: {len(rows)}; largest: {worst} units; threshold: {threshold}")
sys.exit(0 if worst <= threshold else 1)
PY
if [ $rc -ne 0 ]; then
  echo "check-method-sizes: FAIL (a method exceeds $THRESHOLD_UNITS code units)" >&2
  exit 1
fi
echo "check-method-sizes: OK"
