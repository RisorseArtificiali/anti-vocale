#!/usr/bin/env python3
"""TASK-1139 catalog-health check: every pinned model file in the shipped
catalogs is reachable, carries its pinned size, and (with --full) hashes to
its pinned sha256. This is the check the user-facing download performs
implicitly at request time; here it runs against the catalog SOURCES so a
rotten pin or a dead upstream surfaces in CI instead of in a user's error
card (issue #207 class).

Modes:
  default            HEAD every pinned URL: HTTP reachability + Content-Length
                     equals the pinned size (when the entry pins one).
                     Entries flagged requiresAuth (gated HF repos the app
                     downloads with the user's stored token) are skipped
                     with an INFO line, not a finding.
  --full             stream every file and verify sha256 (slow, tens of GB).
  --sample N         with --full, hash only every Nth pinned file; with
                     --rotate the ISO week advances the slice, so N weekly
                     runs (a fixed cron day) cover every pinned file.

Exit 0 = healthy, 1 = at least one finding, 2 = local catalog files unreadable.
Findings print one line each: <catalog> <entry> <file> <problem>.
"""
import argparse
import concurrent.futures
from datetime import date
import glob
import hashlib
import json
import os
import sys
import urllib.request

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = os.path.join(REPO, "app", "src", "main", "assets")
UA = "anti-vocale-catalog-health/1.0"

# The three third-party CDN manifests (schema-1 entry manifests) block
# python's default UA with 403; curl and the app's own fetcher both pass,
# so the checker sends its own UA everywhere (measured 2026-12-07).
OPENER_HEADERS = {"User-Agent": UA}


def entry_requires_auth(entry, f):
    """The catalog's own flag: gated repos (the Gemma LLM entries) are
    downloaded WITH the user's stored HF token by the app (ModelDownloader's
    checkPublicAccess -> getEffectiveToken flow, with the clean
    add-your-token error when absent). A tokenless probe of a gated entry
    EXPECTS 401; that is not rot, so the checker reports it info-only."""
    return bool(f.get("requiresAuth") or entry.get("requiresAuth"))


def history_findings(catalog, entry, f):
    """TASK-1226 slice 1: the offline pin-history schema check. History rows
    name SUPERSEDED revisions (accepted by the BUILT-IN catalog's load gates
    alongside the current pin; entry imports pin their own records, so the
    rows are schema surface there); their bytes are historical facts a
    mutable resolve/ path can no longer serve, so they are validated
    structurally here and NEVER probed against the network (a HEAD would
    answer with whatever the path serves today, proving nothing about the
    superseded pin)."""
    if not isinstance(f, dict):
        return []
    rows = f.get("history")
    if rows is None:
        return []
    name = f.get("name") or "?"
    out = []
    if not isinstance(rows, list):
        return [f"{catalog} {entry} {name} HISTORY-NOT-A-LIST"]
    if len(rows) > 3:
        out.append(f"{catalog} {entry} {name} HISTORY-EXCEEDS-BOUND rows={len(rows)} (max 3)")
    seen = {(f.get("sha256") or "").lower()}
    for row in rows:
        if not isinstance(row, dict):
            out.append(f"{catalog} {entry} {name} HISTORY-ROW-NOT-OBJECT")
            continue
        unknown = [k for k in row.keys() if k not in ("name", "sha256", "size")]
        if unknown:
            out.append(f"{catalog} {entry} {name} HISTORY-UNKNOWN-KEY {','.join(unknown)}")
        if row.get("name") != name:
            out.append(f"{catalog} {entry} {name} HISTORY-ROW-MISNAMED row={row.get('name')}")
        sha = row.get("sha256") or ""
        if len(sha) != 64 or any(c not in "0123456789abcdefABCDEF" for c in sha):
            out.append(f"{catalog} {entry} {name} HISTORY-SHA-NOT-64-HEX")
        elif sha.lower() in seen:
            out.append(f"{catalog} {entry} {name} HISTORY-SHA-DUPLICATE {sha[:12]}")
        else:
            seen.add(sha.lower())
        size = row.get("size")
        if size is not None and (not isinstance(size, int) or isinstance(size, bool) or size <= 0):
            out.append(f"{catalog} {entry} {name} HISTORY-SIZE-INVALID size={size}")
    return out


def catalog_entries():
    """Yield (catalog_name, entry_dict, file_dict) for every pinned file."""
    bundled = json.load(open(os.path.join(ASSETS, "models_catalog.json")))
    for group in bundled.get("models", bundled if isinstance(bundled, list) else []):
        gid = group.get("id", "?") if isinstance(group, dict) else "?"
        for variant in group.get("variants", [group]) if isinstance(group, dict) else []:
            for f in variant.get("files", []) + variant.get("supplements", []):
                yield "models_catalog", variant, f
    for path in sorted(glob.glob(os.path.join(ASSETS, "external-catalog", "*.json"))):
        base = os.path.basename(path)
        if base.startswith("index"):
            continue
        entry = json.load(open(path))
        for f in entry.get("files", []):
            yield base, entry, f


def resolve_url(entry, f):
    """A file carries its own url, or the owning entry names the HF repo and
    the file name joins under resolve/main (the built-in catalog layout).

    A repo may carry a SUBPATH (owner/name/dir, the GigaAM v4 layout): the
    repo id is the first two segments and the subpath joins AFTER
    resolve/main, mirroring the app's HfUrls.fileUrl (the v1.18.0 sweep
    404s were the subpath landing before the branch segment)."""
    if f.get("url"):
        return f["url"]
    name = f.get("name")
    if not name:
        return None
    repo = f.get("repo") or (entry.get("source") or {}).get("repo")
    if repo:
        segments = [s for s in repo.strip("/").split("/") if s]
        if len(segments) < 2:
            return None
        repo_id = "/".join(segments[:2])
        subpath = "/".join(segments[2:])
        path = f"{subpath}/{name}" if subpath else name
        return f"https://huggingface.co/{repo_id}/resolve/main/{path}"
    return None


def head(url):
    req = urllib.request.Request(url, method="HEAD", headers=OPENER_HEADERS)
    with urllib.request.urlopen(req, timeout=60) as r:
        return r.status, r.headers.get("Content-Length")


def verify_sha(url, expected):
    req = urllib.request.Request(url, headers=OPENER_HEADERS)
    h = hashlib.sha256()
    n = 0
    with urllib.request.urlopen(req, timeout=1800) as r:
        while True:
            chunk = r.read(1 << 20)
            if not chunk:
                break
            h.update(chunk)
            n += len(chunk)
    return h.hexdigest() == expected, n


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--full", action="store_true", help="verify sha256, not just HEAD")
    ap.add_argument("--sample", type=int, default=1, help="with --full, hash every Nth file")
    ap.add_argument("--rotate", action="store_true",
                    help="with --sample, advance the slice by the ISO week "
                         "so N weekly runs cover every pinned file")
    ap.add_argument("--jobs", type=int, default=8)
    args = ap.parse_args()

    findings = []
    def entry_name_of(entry):
        return entry.get("name") or entry.get("id") or entry.get("dirName") or "?"

    tasks = []  # (catalog, entry, f, url, index)
    for i, (cat, entry, f) in enumerate(catalog_entries()):
        url = resolve_url(entry, f)
        entry_name = entry_name_of(entry)
        # TASK-1226: the pin-history schema is validated offline for every
        # file, gated or not (the rows are historical facts, never probed).
        findings.extend(history_findings(cat, entry_name, f))
        if not url:
            findings.append(f"{cat} {entry_name} {f.get('name')} NO-URL (no url and no repo)")
            continue
        if entry_requires_auth(entry, f):
            print(f"INFO {cat} {entry_name} {f.get('name')} gated (requiresAuth): "
                  "skipped by the tokenless probe; the app downloads it with the "
                  "user's HF token")
            continue
        tasks.append((cat, entry, f, url, i))


    def head_task(t):
        cat, entry, f, url, i = t
        entry_name = entry_name_of(entry)
        try:
            _, length = head(url)
        except Exception as e:
            return f"{cat} {entry_name} {f.get('name')} UNREACHABLE {type(e).__name__}: {e}"
        pinned = f.get("size")
        if pinned is not None and length is not None and int(length) != int(pinned):
            return (f"{cat} {entry_name} {f.get('name')} SIZE-MISMATCH "
                    f"pinned={pinned} remote={length}")
        return None

    with concurrent.futures.ThreadPoolExecutor(args.jobs) as ex:
        for res in ex.map(head_task, tasks):
            if res:
                findings.append(res)

    if args.full:
        step = max(1, args.sample)
        # --rotate: the ISO week sets the slice's offset, so N weekly runs
        # (a fixed cron day) walk all N residue classes and cover every
        # pinned file; without it the slice is a fixed set (the CI wiring
        # round caught the difference: a slice re-hashes the same 17 files
        # forever and never touches the rest).
        offset = (date.today().isocalendar()[1] % step) if args.rotate else 0
        subset = [t for t in tasks
                  if (t[4] - offset) % step == 0 and t[2].get("sha256")]
        unpinned = [t for t in tasks if not t[2].get("sha256")]
        for cat, entry, f, _, _ in unpinned:
            findings.append(f"{cat} {entry_name} {f.get('name')} NO-SHA256-PIN")
        def sha_task(t):
            cat, entry, f, url, i = t
            entry_name = entry_name_of(entry)
            expected = f.get("sha256")
            if not expected:
                return None  # TASK-661 pins everything in models_catalog; external
                # entries pin by construction, so absence is itself a finding.
            try:
                ok, _ = verify_sha(url, expected)
            except Exception as e:
                return f"{cat} {entry_name} {f.get('name')} FETCH-FAILED {type(e).__name__}: {e}"
            if not ok:
                return f"{cat} {entry_name} {f.get('name')} SHA256-MISMATCH"
            return None
        with concurrent.futures.ThreadPoolExecutor(2) as ex:
            for res in ex.map(sha_task, subset):
                if res:
                    findings.append(res)

    total = len(tasks)
    print(f"catalog-health: {total} pinned files checked"
          f"{' (full sha256)' if args.full else ' (HEAD only)'}")
    for f in findings:
        print("FINDING", f)
    if not findings:
        print("catalog-health: all pinned files healthy")
    sys.exit(1 if findings else 0)


if __name__ == "__main__":
    main()
