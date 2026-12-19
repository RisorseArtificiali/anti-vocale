#!/usr/bin/env python3
"""PreToolUse guard: a commit must not add blocking I/O to a main-thread
coroutine.

Incident class (Crashlytics 1.18.2 field samples, triaged 2026-12-19):
onModelSelected launched on viewModelScope (Dispatchers.Main.immediate by
default) and streamed a picked .litertlm (hundreds of MB) through
copyTo on the main thread; the UI froze until the system ANR'd input
dispatch (Samsung A73, Android 16). The reviewer can miss a missing
withContext because the blocking call sits in a private helper.

Mechanical check, run on the STAGED diff only: any ADDED line that calls
a blocking-I/O primitive (stream copy, file streams, ContentResolver
openInputStream/openOutputStream, File.readBytes/writeBytes) in a
ViewModel/Activity/Composable source file must carry its dispatcher with
it: a Dispatchers.IO marker within the same hunk (the wrap, a nearby
withContext, or an explicit suspend-io helper). Otherwise block; the fix
is to wrap the call, not to argue with the grep.

Escape: `#mtio-escape` appended to the command with a stated
justification (a genuinely non-blocking primitive, or IO already
dispatched one frame up outside the hunk).
"""
import json
import re
import subprocess
import sys

MARKER = "#mtio-escape"

# Blocking primitives worth grepping (deliberately concrete: no
# contentResolver.query, which is a bounded cursor read).
BLOCKING = re.compile(
    r"\.copyTo\(|FileOutputStream\(|FileInputStream\("
    r"|openInputStream\(|openOutputStream\("
    r"|\.readBytes\(\)|\.writeBytes\(|readText\(\s*\)"
)

# Where main-thread reachability is the default (viewModelScope = Main).
SCOPE = re.compile(r"/(ui|receiver|service)/")

def main() -> None:
    payload = json.load(sys.stdin)
    if payload.get("tool_name") != "Bash":
        return
    command = payload.get("tool_input", {}).get("command", "")
    if MARKER in command or "git commit" not in command:
        return

    staged = subprocess.run(
        ["git", "diff", "--cached", "-U5", "--", "*.kt"],
        capture_output=True, text=True, timeout=10,
    ).stdout
    if not staged:
        return

    hits = []
    current_file = None
    hunk_has_io_dispatch = False
    hunk_lines = []
    for line in staged.splitlines():
        if line.startswith("+++ b/"):
            if hunk_lines and current_file:
                hits.extend(check_hunk(current_file, hunk_lines))
            current_file = line[6:]
            hunk_lines, hunk_has_io_dispatch = [], False
        elif line.startswith("@@"):
            if hunk_lines and current_file:
                hits.extend(check_hunk(current_file, hunk_lines))
            hunk_lines = []
        else:
            hunk_lines.append(line)

    if hunk_lines and current_file:
        hits.extend(check_hunk(current_file, hunk_lines))

    if not hits:
        return

    listing = "\n".join(f"  - {f}:{ln}: {what}" for f, ln, what in hits)
    sys.stderr.write(
        "main-thread-io-guard: the staged diff adds blocking I/O without "
        "its dispatcher (the 2026-12-19 ANR class: viewModelScope.launch "
        "defaults to Main):\n" + listing + "\n"
        "Wrap the call in withContext(Dispatchers.IO) (or point at the "
        "existing wrap one frame up), then retry; escape once with "
        "`#mtio-escape` and a stated justification.\n")
    sys.exit(2)

def check_hunk(fname: str, lines: list):
    if not SCOPE.search(fname):
        return []
    out = []
    # The hunk counts as dispatched when it ITSELF carries the IO marker:
    # the wrap is almost always added in the same edit.
    dispatched = any("Dispatchers.IO" in l for l in lines)
    if dispatched:
        return []
    for i, l in enumerate(lines):
        if l.startswith("+") and BLOCKING.search(l):
            ln = i  # hunk-local index is enough to point the human
            out.append((fname, ln, l[1:].strip()[:90]))
    return out

if __name__ == "__main__":
    main()
