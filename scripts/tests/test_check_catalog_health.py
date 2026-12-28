"""Unit tests for scripts/check-catalog-health.py's URL derivation."""
from __future__ import annotations

import importlib.util
import sys
from pathlib import Path

_SCRIPT_PATH = str(Path(__file__).resolve().parent.parent / "check-catalog-health.py")
_spec = importlib.util.spec_from_file_location("check_catalog_health", _SCRIPT_PATH)
mod = importlib.util.module_from_spec(_spec)
sys.modules["check_catalog_health"] = mod
_spec.loader.exec_module(mod)


def _entry(repo):
    return {"id": "x", "source": {"kind": "huggingface", "repo": repo}}


def test_plain_repo_builds_the_canonical_url():
    url = mod.resolve_url(_entry("csukuangfj/parakeet"), {"name": "model.onnx"})
    assert url == "https://huggingface.co/csukuangfj/parakeet/resolve/main/model.onnx"


def test_subpath_repo_joins_after_resolve_main():
    # The GigaAM v4 layout: the subpath must NOT land before the branch
    # segment (that shape 404s; it is the v1.18.0 sweep failure).
    url = mod.resolve_url(
        _entry("Altushkins/GigaAM-v4-onnx/gigaam-v4-rnnt"),
        {"name": "encoder.int8.onnx"},
    )
    assert url == (
        "https://huggingface.co/Altushkins/GigaAM-v4-onnx/resolve/main/"
        "gigaam-v4-rnnt/encoder.int8.onnx"
    )


def test_deep_subpath_stays_intact():
    url = mod.resolve_url(_entry("owner/repo/a/b"), {"name": "f.bin"})
    assert url == "https://huggingface.co/owner/repo/resolve/main/a/b/f.bin"


def test_file_level_url_wins():
    url = mod.resolve_url(_entry("owner/repo"), {"name": "f", "url": "https://cdn/f"})
    assert url == "https://cdn/f"


def test_no_repo_yields_none():
    assert mod.resolve_url({"id": "x"}, {"name": "f"}) is None


# TASK-1318: the mutable-URL rule (rationale in the script's
# mutable_url_findings docstring).

def test_community_resolve_main_url_is_a_finding():
    f = {"name": "f.onnx", "url": "https://huggingface.co/o/r/resolve/main/f.onnx"}
    assert mod.mutable_url_findings("x.json", "E", f) == [
        "x.json E f.onnx MUTABLE-URL resolve/main"
    ]


def test_tag_revision_url_is_a_finding():
    # a tag pins a movable reference exactly like main does
    f = {"name": "m.onnx", "url": "https://huggingface.co/o/r/resolve/v2.3/m.onnx"}
    assert mod.mutable_url_findings("x.json", "E", f) == [
        "x.json E m.onnx MUTABLE-URL resolve/v2.3"
    ]


def test_pinned_revision_url_is_not_a_finding():
    f = {"name": "f.onnx",
         "url": "https://huggingface.co/o/r/resolve/" + "a" * 40 + "/f.onnx"}
    assert mod.mutable_url_findings("x.json", "E", f) == []


def test_sha256_repo_revision_url_is_not_a_finding():
    f = {"name": "f.onnx",
         "url": "https://huggingface.co/o/r/resolve/" + "b" * 64 + "/f.onnx"}
    assert mod.mutable_url_findings("x.json", "E", f) == []


def test_builtin_catalog_rows_are_out_of_scope():
    # resolve_url CONSTRUCTS resolve/main for repo-based built-in rows;
    # the rule guards the community catalog only.
    f = {"name": "m.onnx",
         "url": "https://huggingface.co/o/r/resolve/main/m.onnx"}
    assert mod.mutable_url_findings("models_catalog", "E", f) == []


def test_community_row_without_its_own_url_is_a_finding():
    # the built-in repo+name form is not importable for a community row
    # (the app downloads community files by their explicit url), so a
    # copy-paste of that form must surface here, not ride the probe
    f = {"name": "m.onnx", "repo": "o/r"}
    assert mod.mutable_url_findings("x.json", "E", f) == [
        "x.json E m.onnx NO-EXPLICIT-URL community rows download by their own url"
    ]


def test_allowlisted_leftover_is_not_a_finding(monkeypatch):
    # decoupled from the production table (empty since TASK-1330): a
    # parked URL must pass in ANY table state, so park a synthetic one
    # instead of skipping when the real table happens to be empty
    url = "https://huggingface.co/o/r/resolve/main/f.txt"
    monkeypatch.setattr(mod, "RESOLVE_MAIN_ALLOWLIST", {url: "12"})
    assert mod.mutable_url_findings("x.json", "E", {"name": "f", "url": url}) == []


def test_every_remaining_movable_url_is_an_allowlisted_leftover():
    # The class cannot return: this rides the check's own row source and
    # rule, so every real community row passes through the real gate,
    # and the distinct movable-URL set must equal the allowlist exactly
    # (a stale allowlist key for a URL that later got pinned fails too).
    # The urls set mirrors the rule's scope: built-ins are exempt.
    urls = set()
    findings = []
    for cat, entry, f in mod.catalog_entries():
        name = entry.get("name") or entry.get("id") or entry.get("dirName") or "?"
        findings.extend(mod.mutable_url_findings(cat, name, f))
        if cat == "models_catalog":
            continue
        u = f.get("url") or ""
        if mod.movable_revision(u) is not None:
            urls.add(u)
    assert findings == []
    allow = set(mod.RESOLVE_MAIN_ALLOWLIST)
    assert urls == allow, (
        f"unallowlisted movable URLs: {sorted(urls - allow)}; "
        f"stale allowlist keys: {sorted(allow - urls)}"
    )
