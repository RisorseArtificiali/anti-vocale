#!/usr/bin/env python3
"""PostToolUse hook (Bash): validate res/values*/strings.xml after shell
mutations.

The PreToolUse twin (check-strings-escapes.py) only sees Write|Edit tool
calls; bulk edits through python/sed heredocs in Bash bypass it, and that
is exactly how an unescaped apostrophe reached values/strings.xml on
2026-12-15 (the English "app's" in metric_awards_provenance; caught only
at compile time as "Invalid unicode escape sequence"). This hook re-runs
the same validator over the FILES after every Bash call, so any mutation
path surfaces the bad string immediately instead of at the next build.
"""
import glob
import os
import re
import sys

STRING_RE = re.compile(r"<string\b[^>]*>(.*?)</string>", re.S)


def unescaped_apostrophes(content: str):
    findings = []
    for m in STRING_RE.finditer(content):
        body = m.group(1)
        if body.startswith('"') and body.endswith('"') and len(body) >= 2:
            continue
        for i, ch in enumerate(body):
            if ch == "'" and (i == 0 or body[i - 1] != "\\"):
                findings.append(body[max(0, i - 25):i + 25].strip())
                break
    return findings


def main() -> int:
    bad = []
    for path in sorted(glob.glob("app/src/main/res/values*/strings.xml")):
        try:
            with open(path, encoding="utf-8") as fh:
                findings = unescaped_apostrophes(fh.read())
        except OSError:
            continue
        for f in findings:
            bad.append(f"{path}: ...{f}...")
    if bad:
        print("UNESCAPED APOSTROPHE in string resources (escape as \\' or "
              "double-quote the whole body):", file=sys.stderr)
        for b in bad:
            print("  " + b, file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
