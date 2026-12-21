#!/usr/bin/env bash
# Find and connect the RMX3853 when adb has lost it (TASK: the recurring
# "phone not on adb" class, diagnosed 2026-12-21).
#
# WHY THE PHONE DROPS: adb tracks it by mDNS name
# (adb-b51d20e6-XDR829 (2)._adb-tls-connect._tcp); wireless debugging
# rotates its port every 30-60 min and the adb server only follows via mDNS
# advertisements, which are multicast. Multicast crosses neither the
# WireGuard overlay nor a dozing Wi-Fi stack (ColorOS power save), so a
# missed advertisement at rotation time silently drops the device.
# adb connect on the LAST port fails (stale); this script finds the
# CURRENT port by scanning and connects to it. Never runs adb disconnect.
#
# Usage: scripts/adb-find-phone.sh [vpn-ip]   (default 192.168.30.2)
set -euo pipefail

ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
IP="${1:-192.168.30.2}"

if "$ADB" devices | grep -q "^[^[:space:]]*[[:space:]]*device$" && \
   ! "$ADB" devices | grep -q "emulator-only"; then
  # A real device is already attached (more than just emulators).
  if "$ADB" devices | grep -v "emulator" | grep -q "device$"; then
    echo "already attached:"; "$ADB" devices; exit 0
  fi
fi

echo "phone not on adb; probing ${IP}..."
if ! ping -c 1 -t 3 "$IP" >/dev/null 2>&1; then
  echo "unreachable: ${IP} (VPN down or phone off). Re-enable wireless debugging on the phone." >&2
  exit 1
fi

# BSD xargs (macOS) exits non-zero when a probe child dies by SIGPIPE after
# head -1 closes the pipe; under pipefail that aborts the script on the
# SUCCESS path (review finding, reproduced on this host). The inner || true
# absorbs the abort while head still delivers the first hit.
PORT=$( ( (seq 20000 39999; seq 40000 59999) | xargs -P 250 -I{} sh -c \
  "nc -z -G 1 $IP {} 2>/dev/null && echo {}" || true ) | head -1 )
if [ -z "$PORT" ]; then
  echo "no open wireless-debugging port found on ${IP}" >&2
  exit 1
fi

"$ADB" connect "${IP}:${PORT}"
"$ADB" devices
