#!/usr/bin/env python3
"""PreToolUse hook (Bash): serialize gradle builds on this machine.

The failure class (2026-12-11 KSP caches, 2026-12-15 ModelViewModelBundleLinkTest
timeout): a foreground gradle command run while a background suite is still
building corrupts or starves the shared build state and produces flaky reds
that pass in isolation. Concurrency here costs hours of triage for zero gain.

Protocol: every long gradle invocation (full suites, lint batteries, release
builds) runs under `flock /tmp/anti-vocale-gradle.lock`, which holds the lock
for the whole build. This hook checks that lock before allowing ANY gradle
command through: if it is held, the command is blocked with the instruction
to wait. The check-then-run race is milliseconds against build times of
minutes, which is the scale that actually collides.

Quick interactive gradle calls (single-module test filters, assemble) may run
unwrapped; they are still guarded by this check against any in-flight locked
build, and they finish before a subsequent locked build starts.
"""
import json
import os
import subprocess
import sys

LOCK = "/tmp/anti-vocale-gradle.lock"


def gradle_command(cmd: str) -> bool:
    if "./gradlew" in cmd or "gradle " in cmd or cmd.strip().endswith("gradlew"):
        # the flock wrapper itself is the sanctioned form; the check below
        # still applies to it (a held lock blocks the wrapped one too, which
        # is correct: it would otherwise queue silently and mislead)
        return True
    return False


def main() -> int:
    try:
        payload = json.load(sys.stdin)
    except Exception:
        return 0
    if payload.get("tool_name") != "Bash":
        return 0
    cmd = (payload.get("tool_input") or {}).get("command", "")
    if not gradle_command(cmd):
        return 0
    if not os.path.exists(LOCK):
        return 0
    probe = subprocess.run(
        ["flock", "-n", LOCK, "-c", "true"], capture_output=True)
    if probe.returncode == 0:
        return 0  # lock file exists but is free: stale leftover, allow
    print(
        "gradle-serial-guard: another gradle build holds "
        "/tmp/anti-vocale-gradle.lock (a background suite or a locked build "
        "is still running). Do not start a concurrent gradle command on this "
        "machine: the shared KSP/build state corrupts and produces flaky "
        "reds that pass in isolation (2026-12-11, 2026-12-15). Wait for the "
        "running build to finish, or check on it instead.",
        file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main())
