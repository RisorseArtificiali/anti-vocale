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

if "$ADB" devices | grep -v "emulator" | grep -q "device$"; then
  # A real device is already attached (not emulators only).
  echo "already attached:"; "$ADB" devices; exit 0
fi

echo "phone not on adb; probing ${IP}..."
if ! ping -c 1 -t 3 "$IP" >/dev/null 2>&1; then
  echo "unreachable: ${IP} (VPN down or phone off). Re-enable wireless debugging on the phone." >&2
  exit 1
fi

# BSD xargs (macOS) exits non-zero when a probe child dies by SIGPIPE after
# a downstream pipe closes; under pipefail that aborts the script on the
# SUCCESS path (review finding, reproduced on this host). All candidate
# ports are collected first, then tried in order: the first open TCP port
# is not necessarily adb's (any app can hold a high port), so one failed
# connect must not abort the scan.
CANDIDATES=$( ( seq 20000 59999 | xargs -P 250 -I{} sh -c \
  "nc -z -G 1 $IP {} 2>/dev/null && echo {}" || true ) )
for PORT in $CANDIDATES; do
  if "$ADB" connect "$IP:$PORT" 2>/dev/null | grep -q "connected"; then
    echo "connected: $IP:$PORT"
    "$ADB" devices
    exit 0
  fi
done
echo "no wireless-debugging port accepted a connect on ${IP}" >&2
exit 1
