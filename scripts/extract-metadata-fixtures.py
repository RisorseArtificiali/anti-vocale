#!/usr/bin/env python3
"""Ground-truth ONNX metadata fixtures for the bundled catalog (TASK-413, GH #68).

For every bundled catalog entry whose load path runs the metadata scan
(flags.skipMetadataCheck not set, mirroring SherpaBackend.loadModel), reads the
encoder ONNX of every variant from a local download cache and records the
encoder's actual metadata_props keys into small JSON fixtures under
app/src/test/resources/metadata-fixtures/. MetadataFixturesContractTest then
asserts that SherpaBackend.requiredMetadataKeys(entry) is a SUBSET of the
fixture keys, so the guard can never demand what the artifact does not carry
(the exact condition that shipped qwen3 broken for five releases).

Extraction method (honest description):
  ONNX ModelProto carries metadata_props as repeated StringStringEntryProto
  records (field 14, wire type 2: tag byte 0x72, varint length, then an inner
  message whose field 1, tag 0x0A, is the length-prefixed key). We read the
  HEAD and TAIL windows of the encoder (2 MiB each, mirroring the production
  scanner's regions), and collect every byte sequence
  that parses as that record shape with a printable UTF-8 key. The pip `onnx`
  package is NOT assumed; this is a minimal, shape-validated protobuf read of
  the one field we need. The window mirrors the production scanner (GH #182):
  the HEAD and the TAIL, 2 MiB each, because writers place metadata_props at
  either end (python-onnx serializes them after the graph; the bnoordhuis
  canary exports emit them at the very start). Coincidental byte shapes could in theory fake a
  record, but every accepted record must carry consistent varint lengths end
  to end; review the generated diff (a handful of human-readable keys per
  model) when regenerating.

  The 2 MiB window is deliberately the PRODUCTION window, not a larger one:
  if a future export put required keys outside it, the fixture would not see
  them either, and the contract test would fail exactly where production
  would falsely reject the model at load time.

  ACCEPTED READER ASYMMETRY (code-review, TASK-1082): this script walks
  proper protobuf records; the production scanner computes key presence by
  raw byte containment and values by first-needle scan. The walk is the
  STRICTER reader, so any divergence surfaces as a MISSING key (a false
  alarm in the contract test), never as a phantom-present key green-lighting
  what production would reject. If that false-alarm class ever fires on a
  real entry, mirror the production byte-scan semantics here rather than
  loosening the test.

Cache layout: for variant files, both conventions are probed, in order:
  <cache>/<entry-id>__<variant-name>/<file>   (the TASK-661 pin-cache convention)
  <cache>/<variant-dir-name>/<file>           (the catalog dirName convention)
Entries (or variants) missing from the cache are LISTED and skipped with exit
0, so partial caches work; a variant missing anywhere skips the WHOLE entry
(a partial fixture would green-light partial ground truth). Every encoder
found is SHA-256 verified against the catalog pin first: fixtures are only
generated from the exact published artifact. An entry with NO fixture makes
MetadataFixturesContractTest fail with a regeneration hint; that is the
intended tripwire for catalog changes.

Regenerate on every model update (new pins, new variants, new entries):
  scripts/extract-metadata-fixtures.py --cache ~/tmp-pins
  (then commit the regenerated fixtures together with the catalog change)
"""

import argparse
import hashlib
import json
import sys
from pathlib import Path

# Mirrors SherpaBackend.ONNX_METADATA_SCAN_LIMIT (2 MiB).
SCAN_WINDOW_BYTES = 2 * 1024 * 1024

# Protobuf shapes: ModelProto.metadata_props record (field 14, wire type 2)
# and StringStringEntryProto.key (field 1, wire type 2) / .value (field 2).
METADATA_PROPS_TAG = 0x72
ENTRY_KEY_TAG = 0x0A
ENTRY_VALUE_TAG = 0x12


def repo_root() -> Path:
    return Path(__file__).resolve().parent.parent


# ---------------------------------------------------------------------------
# Community-catalog mode (TASK-1082): fixtures for the EXTERNAL catalog.
# The built-in mode records KEYS (the load-guard subset contract); the
# community mode records the VALUES the importer's value probes read
# (model_type, feat_dim, is_giga_am, vocab_size, ...) from each published
# entry's role file, because the 1146 regression class was a probe change
# rejecting an entry we had already published, which no key-set contract
# can see. CommunityCatalogImportGateTest replays every fixture through
# the production gate decisions.

FAMILY_ROLE_KEYWORD = {
    "TRANSDUCER": "encoder",
    "WHISPER": "encoder",
    "CTC": "encoder",
    "CANARY": "encoder",
    "MOONSHINE": "encoder",
    "SENSE_VOICE": "model",
    "DOLPHIN": "model",
}


def community_role_file(entry: dict):
    """The source file the import's metadata probes read, before the copy
    plan renames it to the canonical role name.

    Keyword per family mirroring ModelFamilySupport.metadataFileRole
    (encoder for the rnmt/whisper/ctc/canary/moonshine shapes, model for
    sense-voice/dolphin), single-onnx fallback for the flat CTC exports
    (indicconformer and friends ship model.int8.onnx + tokens only).
    CommunityCatalogImportGateTest asserts this pick equals the PRODUCTION
    buildCopyPlan's source for the canonical role, so a drift here fails a
    test instead of quietly extracting the wrong file.
    """
    onnx = [
        f for f in entry["files"]
        if f["name"].endswith(".onnx") or f["name"].endswith(".ort")
    ]
    keyword = FAMILY_ROLE_KEYWORD.get(entry.get("family", "TRANSDUCER"), "encoder")
    hit = next((f for f in onnx if keyword in f["name"].lower()), None)
    if hit is not None:
        return hit
    if len(onnx) == 1:
        return onnx[0]
    return None


def download(url: str, target: Path):
    """Streaming fetch into target.tmp then rename (a partial file never
    masquerades as cached; the sha gate would catch it anyway)."""
    import urllib.request

    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = target.with_suffix(target.suffix + ".part")
    with urllib.request.urlopen(url, timeout=120) as resp, open(tmp, "wb") as out:
        while True:
            chunk = resp.read(1024 * 1024)
            if not chunk:
                break
            out.write(chunk)
    tmp.rename(target)


def community_main(args) -> int:
    import urllib.error

    entries_dir = args.catalog_dir
    out_dir = args.out
    entry_files = sorted(
        p for p in entries_dir.glob("*.json") if not p.name.startswith("index")
    )
    out_dir.mkdir(parents=True, exist_ok=True)
    written, missing = [], []
    for path in entry_files:
        entry = json.loads(path.read_text(encoding="utf-8"))
        role = community_role_file(entry)
        if role is None:
            missing.append(f"{path.name}: no unambiguous metadata-role file")
            continue
        cachedir = args.cache / path.stem
        source = cachedir / role["name"]
        if not (source.is_file() and source.stat().st_size > 0):
            if not args.download:
                missing.append(
                    f"{path.name}: role file not in cache: {role['name']} "
                    f"(expected under {cachedir}; rerun with --download to fetch)"
                )
                continue
            try:
                print(f"  downloading {path.stem}/{role['name']} "
                      f"({role.get('size', 0) // 1024 // 1024} MiB)...")
                download(role["url"], source)
            except (urllib.error.URLError, OSError) as exc:
                missing.append(f"{path.name}: download failed for {role['name']}: {exc}")
                continue
        pin = role.get("sha256")
        actual = sha256_of(source)
        if pin and actual != pin:
            missing.append(
                f"{path.name}: sha256 mismatch for {source.name}: entry pins {pin}, "
                f"file is {actual}; delete the cache entry and rerun"
            )
            continue
        head, tail = read_scan_windows(source)
        values = {}
        for window in (head, tail):
            values.update(extract_metadata_pairs(window))
        fixture = {
            "entry": path.name,
            "family": entry.get("family", "TRANSDUCER"),
            "modelType": entry.get("modelType", ""),
            "roleFile": role["name"],
            "encoderSha256": actual,
            "scanWindowBytes": SCAN_WINDOW_BYTES,
            "generatedBy": "scripts/extract-metadata-fixtures.py --community",
            "values": dict(sorted(values.items())),
        }
        target = out_dir / path.name
        target.write_text(
            json.dumps(fixture, indent=2, sort_keys=True) + "\n", encoding="utf-8"
        )
        written.append(path.name)
        print(f"wrote {target.relative_to(repo_root())} "
              f"({len(values)} pairs from {role['name']})")
    # Stale fixtures for REMOVED entries would silently keep the contract
    # green for an entry that no longer ships: sweep them. The sweep keys on
    # the published entry set, NOT on this run's `written`: an entry that
    # merely failed to download (flaky network, sha mismatch) keeps its
    # existing valid fixture, per the partial-cache contract below.
    published_names = {p.name for p in entry_files}
    for stale in out_dir.glob("*.json"):
        if stale.name not in published_names:
            stale.unlink()
            print(f"  removed stale fixture: {stale.name}")
    print()
    print(f"community fixtures written: {len(written)} of {len(entry_files)}")
    if missing:
        print("MISSING (skipped, exit 0 so partial caches work):")
        for line in missing:
            print(f"  - {line}")
        print(
            "CommunityCatalogImportGateTest will fail for these entries until "
            "the fixture exists; rerun with --download."
        )
    return 0


def read_varint(buf: bytes, pos: int):
    """Protobuf varint at pos: (value, next_pos) or (None, pos)."""
    value = 0
    shift = 0
    while pos < len(buf):
        b = buf[pos]
        pos += 1
        value |= (b & 0x7F) << shift
        if not (b & 0x80):
            return value, pos
        shift += 7
        if shift > 63:
            return None, pos
    return None, pos


def iter_metadata_records(buf: bytes):
    """Yield (printable key, value-or-None) from one scan window.

    The ONE record walk both consumers derive from: the built-in key
    contract keeps a key whose value is absent or non-printable (a
    required key with a binary value is still PRESENT to the production
    scanner), the community values map drops those pairs. A naive
    keys-from-pairs derivation would silently lose such keys and fail the
    built-in contract wrongly.
    """
    pos = buf.find(METADATA_PROPS_TAG)
    while pos != -1:
        length, after = read_varint(buf, pos + 1)
        if length is not None and 1 <= length <= len(buf) - after:
            record = buf[after:after + length]
            if record and record[0] == ENTRY_KEY_TAG:
                key_len, key_pos = read_varint(record, 1)
                if key_len is not None and 1 <= key_len <= len(record) - key_pos:
                    try:
                        key = record[key_pos:key_pos + key_len].decode("utf-8")
                    except UnicodeDecodeError:
                        key = None
                    if key is not None and key.isprintable():
                        value = None
                        vpos = key_pos + key_len
                        if vpos < len(record) and record[vpos] == ENTRY_VALUE_TAG:
                            vlen, vstart = read_varint(record, vpos + 1)
                            if vlen is not None and 0 <= vlen <= len(record) - vstart:
                                try:
                                    value = record[vstart:vstart + vlen].decode("utf-8")
                                except UnicodeDecodeError:
                                    value = None
                        yield key, value
        pos = buf.find(METADATA_PROPS_TAG, pos + 1)


def extract_metadata_keys(tail: bytes):
    """metadata_props keys from the encoder tail (see module docstring)."""
    return sorted({k for k, _ in iter_metadata_records(tail)})


def extract_metadata_pairs(buf: bytes):
    """metadata_props key -> printable value pairs from one scan window
    (the probes consume printable scalars; binary values are recorded as
    absent, which is what a missing key means to every probe)."""
    return {
        k: v
        for k, v in iter_metadata_records(buf)
        if v is not None and v != "" and v.isprintable()
        # "" is absent to production: parseLengthPrefixedValue rejects
        # len < 1, and NeMo writers emit empty values (farsi's
        # normalize_type), so recording "" would replay a key the real
        # importer never sees.
    }


def read_scan_windows(path: Path):
    """The production scanner's regions: head and tail 2 MiB windows (one
    full read covers both when the file is smaller; the overlap branch
    mirrors SherpaBackend.readHeadAndTail)."""
    size = path.stat().st_size
    with open(path, "rb") as fh:
        if size > 2 * SCAN_WINDOW_BYTES:
            head = fh.read(SCAN_WINDOW_BYTES)
            fh.seek(size - SCAN_WINDOW_BYTES)
            tail = fh.read()
        else:
            head = fh.read()
            tail = b""
    return head, tail


def encoder_file(variant: dict) -> dict:
    """The encoder file record, mirroring SherpaBackend.resolveRoles' first
    contains-match on 'encoder' over the variant's file names."""
    match = next((f for f in variant["files"] if "encoder" in f["name"]), None)
    if match is None:
        names = [f["name"] for f in variant["files"]]
        raise SystemExit(f"variant '{variant['name']}' has no encoder file: {names}")
    return match


def locate(cache: Path, entry_id: str, variant: dict, file_name: str):
    for candidate in (
        cache / f"{entry_id}__{variant['name']}" / file_name,
        cache / variant["dirName"] / file_name,
    ):
        if candidate.is_file() and candidate.stat().st_size > 0:
            return candidate
    return None


def sha256_of(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "--cache",
        type=Path,
        default=Path.home() / "tmp-pins",
        help="local model download cache (default: %(default)s)",
    )
    parser.add_argument(
        "--catalog",
        type=Path,
        default=repo_root() / "app/src/main/assets/models_catalog.json",
        help="models_catalog.json (default: %(default)s)",
    )
    parser.add_argument(
        "--out",
        type=Path,
        default=repo_root() / "app/src/test/resources/metadata-fixtures",
        help="fixture output dir (default: %(default)s)",
    )
    parser.add_argument(
        "--community",
        action="store_true",
        help=(
            "generate the EXTERNAL-catalog value fixtures instead "
            "(TASK-1082: community-metadata-fixtures/, the importer value "
            "probes' ground truth for every published entry)"
        ),
    )
    parser.add_argument(
        "--catalog-dir",
        type=Path,
        default=repo_root() / "app/src/main/assets/external-catalog",
        help="external-catalog dir for --community (default: %(default)s)",
    )
    parser.add_argument(
        "--download",
        action="store_true",
        help=(
            "with --community: fetch each entry's role file into the cache "
            "when absent (built-in mode stays cache-only by design)"
        ),
    )
    args = parser.parse_args()

    if args.community:
        args.out = (
            repo_root() / "app/src/test/resources/community-metadata-fixtures"
            if args.out.name == "metadata-fixtures"
            else args.out
        )
        return community_main(args)

    root = repo_root()
    catalog_path = args.catalog
    out_dir = args.out

    catalog = json.loads(catalog_path.read_text(encoding="utf-8"))
    # Production filter: SherpaBackend.loadModel scans every entry that does
    # not set skipMetadataCheck (whisper opts out; its exports carry no
    # vocab_size). This includes the non-TRANSDUCER qwen3-asr entry: its
    # load path runs the scan with the explicit empty key list.
    checked = [m for m in catalog["models"] if not m.get("flags", {}).get("skipMetadataCheck")]

    out_dir.mkdir(parents=True, exist_ok=True)
    written, missing = [], []
    for entry in checked:
        entry_id = entry["id"]
        variants_out = {}
        skipped_reason = None
        for variant in entry["variants"]:
            encoder = encoder_file(variant)
            file_name = encoder["name"]
            source = locate(args.cache, entry_id, variant, file_name)
            if source is None:
                skipped_reason = (
                    f"encoder not in cache: {file_name} "
                    f"(looked under {args.cache}/{entry_id}__{variant['name']}/ "
                    f"and {args.cache}/{variant['dirName']}/)"
                )
                break
            pin = encoder.get("sha256")
            actual = sha256_of(source)
            if pin and actual != pin:
                skipped_reason = (
                    f"sha256 mismatch for {source}: catalog pins {pin}, file is {actual}; "
                    "fixtures are only generated from the exact published artifact"
                )
                break
            head, tail = read_scan_windows(source)
            variants_out[variant["name"]] = {
                "encoder": file_name,
                "sha256": actual,
                "keys": sorted(
                    set(extract_metadata_keys(head)) | set(extract_metadata_keys(tail))
                ),
            }
        if skipped_reason:
            missing.append(f"{entry_id}: {skipped_reason}")
            # Remove any stale fixture so the contract test sees the gap.
            stale = out_dir / f"{entry_id}.json"
            if stale.exists():
                stale.unlink()
                print(f"  removed stale fixture: {stale.name}")
            continue
        fixture = {
            "entryId": entry_id,
            "modelType": entry.get("modelType", ""),
            "generatedBy": "scripts/extract-metadata-fixtures.py",
            "method": (
                "onnx metadata_props keys from the head and tail windows "
                "(2 MiB each) of each pinned encoder (the production scan)"
            ),
            # The production window this extraction used; the contract test
            # asserts it still equals SherpaBackend.ONNX_METADATA_SCAN_LIMIT.
            "scanWindowBytes": SCAN_WINDOW_BYTES,
            "variants": dict(sorted(variants_out.items())),
        }
        target = out_dir / f"{entry_id}.json"
        target.write_text(
            json.dumps(fixture, indent=2, sort_keys=True) + "\n", encoding="utf-8"
        )
        written.append(entry_id)
        key_sets = "; ".join(
            f"{name}={data['keys']}" for name, data in sorted(variants_out.items())
        )
        print(f"wrote {target.relative_to(root)} ({key_sets})")

    print()
    print(f"fixtures written: {len(written)} ({', '.join(written) or '-'})")
    if missing:
        print("MISSING (skipped, exit 0 so partial caches work):")
        for line in missing:
            print(f"  - {line}")
        print(
            "MetadataFixturesContractTest will fail for these entries until the "
            "cache holds their pinned encoders; regenerate after fetching them."
        )
    return 0


if __name__ == "__main__":
    sys.exit(main())
