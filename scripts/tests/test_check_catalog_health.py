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
