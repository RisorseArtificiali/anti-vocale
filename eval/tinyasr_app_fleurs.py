#!/usr/bin/env python3
"""TASK-1410 AC3 device harness: TinyASR WER/CER through the app itself.

Same FLEURS clips and the same scoring as the command-line run (first N clips
per config from eval/.fleurs_cache/work, normalize_it/wer/cer imported from
run_baseline, NOT copied): the app on an emulator does the decoding, driven
through the debug TEST_SPI (op transcribe_file), and the transcript is read
back from the History row (op search + op log_read; the Room database is
streamed out with run-as only when a finished row cannot be found by search,
e.g. an empty transcript, and that fallback is counted in the CSV's foundVia
column).

Run inside eval/.venv (numpy for run_baseline; no sherpa needed):
  .venv/bin/python tinyasr_app_fleurs.py --serial emulator-5604 --n 20 it el en ar
  (or --plan all for every cached config; adb from --adb or $ADB, default "adb")

Outputs (under eval/results/tinyasr-app/): one per-clip CSV per run and one
appended summary line per (config, pack). Numbers only, no private data: the
clips are the cached FLEURS set the desktop harness already uses.
"""
from __future__ import annotations

import argparse
import csv
import json
import re
import subprocess
import sys
import time
from collections import Counter
from pathlib import Path
from statistics import mean

EVAL = Path(__file__).resolve().parent
sys.path.insert(0, str(EVAL))
from run_baseline import normalize_it, wer, cer  # noqa: E402

PKG = "com.antivocale.app.debug"
RECEIVER = f"{PKG}/com.antivocale.app.receiver.TestSpiReceiver"
SPI_ACTION = "com.antivocale.app.TEST_SPI"
APP_FILES = "/data/user/0/com.antivocale.app.debug/files"
PACK_DIR = f"{APP_FILES}/tinyasr"
STAGE_DIR = "files/shared_audio"

# FLEURS config -> (language pin, [packs]) ; the CLI run's mapping (table.txt).
PLAN: dict[str, tuple[str, list[str]]] = {
    "ar_eg": ("ar", ["ar"]),
    "bg_bg": ("bg", ["bg-sr-hr-bs-sl-mk"]),
    "cmn_hans_cn": ("zh", ["zh"]),
    "cs_cz": ("cs", ["pl-cs-sk"]),
    "da_dk": ("da", ["nl-sv-no-da-is-af"]),
    "de_de": ("de", ["fr-de"]),
    "el_gr": ("el", ["el"]),
    "en_us": ("en", ["en-es-it-pt", "en-fa", "en-km", "en-ru-uk"]),
    "es_419": ("es", ["en-es-it-pt"]),
    "et_ee": ("et", ["hu-fi-et"]),
    "fa_ir": ("fa", ["en-fa", "fa"]),
    "fi_fi": ("fi", ["hu-fi-et"]),
    "fr_fr": ("fr", ["fr-de"]),
    "he_il": ("he", ["he"]),
    "hi_in": ("hi", ["hi-mr-ur"]),
    "hr_hr": ("hr", ["bg-sr-hr-bs-sl-mk"]),
    "hu_hu": ("hu", ["hu-fi-et"]),
    "it_it": ("it", ["en-es-it-pt"]),
    "ja_jp": ("ja", ["ja"]),
    "ko_kr": ("ko", ["ko"]),
    "lt_lt": ("lt", ["lt-lv"]),
    "lv_lv": ("lv", ["lt-lv"]),
    "nl_nl": ("nl", ["nl-sv-no-da-is-af"]),
    "pl_pl": ("pl", ["pl-cs-sk"]),
    "pt_br": ("pt", ["en-es-it-pt"]),
    "ro_ro": ("ro", ["ro-sq"]),
    "ru_ru": ("ru", ["en-ru-uk"]),
    "sk_sk": ("sk", ["pl-cs-sk"]),
    "sl_si": ("sl", ["bg-sr-hr-bs-sl-mk"]),
    "sv_se": ("sv", ["nl-sv-no-da-is-af"]),
    "tr_tr": ("tr", ["tr-az"]),
    "uk_ua": ("uk", ["en-ru-uk"]),
    "vi_vn": ("vi", ["vi"]),
    # TASK-1410 round 2: languages whose clips were fetched into the cache
    # from the same public FLEURS parquet (fleurs_bench.get_clips). Pins are
    # the catalog's own language strings (the engine's codes). No CLI twin
    # exists for these rows; where the script has no word spaces (km, my,
    # th, lo, yue) only the CER is reportable, WER is computed anyway.
    "am_et": ("am", ["am"]),
    "be_by": ("be", ["be"]),
    "bn_in": ("bn", ["bn", "gu-bn-pa-si-or-as"]),
    "gu_in": ("gu", ["gu-bn-pa-si-or-as"]),
    "pa_in": ("pa", ["gu-bn-pa-si-or-as"]),
    "as_in": ("as", ["gu-bn-pa-si-or-as"]),
    "or_in": ("or", ["gu-bn-pa-si-or-as"]),
    "km_kh": ("km", ["en-km"]),
    "mr_in": ("mr", ["hi-mr-ur"]),
    "ur_pk": ("ur", ["hi-mr-ur"]),
    "id_id": ("id", ["id-ms"]),
    "ms_my": ("ms", ["id-ms"]),
    "hy_am": ("hy", ["ka-hy"]),
    "ka_ge": ("ka", ["ka-hy"]),
    "kk_kz": ("kk", ["kk-ky"]),
    "ky_kg": ("ky", ["kk-ky"]),
    "ckb_iq": ("ku-Sorani", ["ku"]),
    "mn_mn": ("mn", ["mn"]),
    "my_mm": ("my", ["my"]),
    "af_za": ("af", ["nl-sv-no-da-is-af"]),
    "is_is": ("is", ["nl-sv-no-da-is-af"]),
    "nb_no": ("no-Bokmål", ["nl-sv-no-da-is-af"]),
    "bs_ba": ("bs", ["bg-sr-hr-bs-sl-mk"]),
    "sr_rs": ("sr", ["bg-sr-hr-bs-sl-mk"]),
    "mk_mk": ("mk", ["bg-sr-hr-bs-sl-mk"]),
    "az_az": ("az", ["tr-az"]),
    "kn_in": ("kn", ["ta-te-kn-ml"]),
    "ml_in": ("ml", ["ta-te-kn-ml"]),
    "ta_in": ("ta", ["ta-te-kn-ml"]),
    "te_in": ("te", ["ta-te-kn-ml"]),
    "tg_tj": ("tg", ["tg"]),
    "th_th": ("th", ["th-lo"]),
    "lo_la": ("lo", ["th-lo"]),
    "uz_uz": ("uz-Latn", ["uz"]),
    "yue_hant_hk": ("yue", ["yue"]),
}


class Adb:
    def __init__(self, adb: str, serial: str):
        self.base = [adb, "-s", serial]

    def shell(self, *args: str, timeout: int = 60) -> str:
        return subprocess.run(self.base + ["shell", *args], capture_output=True,
                              text=True, timeout=timeout).stdout.strip()

    def run(self, *args: str, timeout: int = 120) -> subprocess.CompletedProcess:
        return subprocess.run(self.base + [*args], capture_output=True, text=True,
                              timeout=timeout)

    def spi(self, op: str, **extras: str) -> dict:
        cmd = self.base + ["shell", "am", "broadcast", "-a", SPI_ACTION,
                           "-n", RECEIVER, "--es", "op", op]
        for k, v in extras.items():
            cmd += ["--es", k, str(v)]
        out = subprocess.run(cmd, capture_output=True, text=True, timeout=60).stdout
        m = re.search(r'data="(.*)"\s*$', out.strip())
        return json.loads(m.group(1)) if m else {"raw": out.strip()}


def pack_files(adb: Adb, pack: str) -> list[str]:
    out = adb.shell(f"run-as {PKG} ls {PACK_DIR}/tinyasr-{pack} 2>/dev/null")
    return out.split() if out else []


def isolate_pack(adb: Adb, pack: str, lang: str) -> None:
    """The app routes a PINNED language to the FIRST INSTALLED pack covering
    it in catalog order (TranscriptionOrchestrator.tinyasrResolvePack), not to
    the saved path: while one pack's clips run, every OTHER installed pack
    covering that language must be gone. Only en (4 packs) and fa (2) overlap,
    so this deletes at most those siblings and leaves the rest installed."""
    # pack -> languages, straight from PLAN's (lang, packs) pairs
    covers: dict[str, set[str]] = {}
    for cfg, (pl, packs) in PLAN.items():
        for p in packs:
            covers.setdefault(p, set()).add(pl)
    dirs = adb.shell(f"run-as {PKG} ls {PACK_DIR} 2>/dev/null").split()
    for d in dirs:
        name = d.removeprefix("tinyasr-")
        if d.startswith("tinyasr-") and name != pack and lang in covers.get(name, set()):
            rep = adb.spi("clear_orphaned", entry="tinyasr", value=name)
            print(f"  removed sibling pack {name} (covers {lang}): {rep.get('deleted')}", flush=True)


def ensure_pack(adb: Adb, pack: str) -> str:
    """Download the pack through the app if missing; return its dir path."""
    want = {f"{pack}.tzf", "silero_vad.onnx", "tinylid.bin"}
    if not want.issubset(set(pack_files(adb, pack))):
        rep = adb.spi("model_download", entry="tinyasr", value=pack)
        print(f"  download dispatched: {rep.get('dispatched', rep)}", flush=True)
        deadline = time.time() + 900
        stable = 0
        last = ""
        while time.time() < deadline:
            time.sleep(5)
            files = pack_files(adb, pack)
            sig = " ".join(sorted(files))
            stable = stable + 1 if sig == last and want.issubset(set(files)) else 0
            last = sig
            if stable >= 2:
                break
        if not want.issubset(set(pack_files(adb, pack))):
            raise RuntimeError(f"pack {pack} did not land: {pack_files(adb, pack)}")
    return f"{PACK_DIR}/tinyasr-{pack}"


def mark(adb: Adb, tag: str) -> None:
    adb.shell(f"log -t AV1410 '{tag}'")


def completion_after_marker(adb: Adb, tag: str, timeout_s: int) -> tuple[str, str]:
    """Wait for the pipeline's final log line after our marker.

    Returns (kind, line): kind is result|error|timeout.
    """
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        out = adb.shell("logcat -d -v threadtime -s InferenceService:I TinyAsrBackend:I AV1410:I")
        lines = out.splitlines()
        try:
            idx = max(i for i, l in enumerate(lines) if tag in l)
        except ValueError:
            time.sleep(2)
            continue
        for l in lines[idx + 1:]:
            if "Showed result notification" in l:
                return "result", l
            if "Showed error notification" in l:
                return "error", l
        time.sleep(2)
    return "timeout", ""


def loaded_pack_after_marker(adb: Adb, tag: str) -> str:
    """The pack the backend actually loaded for this clip (TinyAsrBackend's
    'loaded pack' line after the marker); '' when it stayed warm."""
    out = adb.shell("logcat -d -v threadtime -s TinyAsrBackend:I AV1410:I")
    lines = out.splitlines()
    try:
        idx = max(i for i, l in enumerate(lines) if tag in l)
    except ValueError:
        return ""
    for l in lines[idx + 1:]:
        m = re.search(r"loaded pack \S*/(tinyasr-\S+)", l)
        if m:
            return m.group(1).removeprefix("tinyasr-")
    return ""


def search_token(ref: str) -> str:
    """A token the transcript very likely contains: most frequent long word,
    or the most frequent CJK character when the text has no spaced words."""
    words = re.findall(r"[\w\u3040-\u30ff\u3400-\u9fff]+", ref)
    long_words = [w for w in words if len(w) >= 3 and re.match(r"^\w+$", w)]
    if long_words and not all(re.match(r"^[\u3040-\u30ff\u3400-\u9fff]+$", w) for w in long_words):
        return Counter(long_words).most_common(1)[0][0]
    chars = [c for c in ref if not c.isspace()]
    return Counter(chars).most_common(1)[0][0] if chars else "e"


def find_row(adb: Adb, task_id: str, token: str) -> tuple[dict | None, str]:
    """Locate the finished row by taskId via search+log_read; DB fallback."""
    seen: set[str] = set()
    for attempt in range(4):
        rep = adb.spi("search", value=token)
        for row in rep.get("rows", []):
            rid = row["id"]
            if rid in seen:
                continue
            seen.add(rid)
            full = adb.spi("log_read", value=rid)
            if full.get("taskId") == task_id:
                if full.get("status") == "SUCCESS" or attempt == 3:
                    return full, "search"
                time.sleep(2)
        time.sleep(2)
    return None, "missed"


def pull_db_row(adb: Adb, task_id: str) -> dict | None:
    """Last-resort read: stream the Room DB (+wal) and find the row."""
    import sqlite3
    import tempfile
    db_name = "anti_vocale_database"
    if db_name not in adb.shell(f"run-as {PKG} ls databases").split():
        return None
    with tempfile.TemporaryDirectory() as td:
        for suffix in ("", "-wal", "-shm"):
            blob = subprocess.run(adb.base + ["exec-out", "run-as", PKG, "cat",
                                              f"databases/{db_name}{suffix}"],
                                  capture_output=True, timeout=120).stdout
            if blob:
                (Path(td) / (db_name + suffix)).write_bytes(blob)
        con = sqlite3.connect(f"file:{Path(td)/db_name}?mode=ro", uri=True)
        try:
            cur = con.execute("SELECT * FROM logs WHERE taskId=?", (task_id,))
            cols = [d[0] for d in cur.description]
            row = cur.fetchone()
            return dict(zip(cols, row)) if row else None
        finally:
            con.close()


def stage_clip(adb: Adb, wav: Path, dev_name: str) -> str:
    adb.run("push", str(wav), f"/data/local/tmp/{dev_name}")
    adb.shell(f"run-as {PKG} cp /data/local/tmp/{dev_name} {STAGE_DIR}/{dev_name}")
    adb.shell(f"rm /data/local/tmp/{dev_name}")
    return f"{APP_FILES}/shared_audio/{dev_name}"


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default="emulator-5604")
    ap.add_argument("--adb", default=None, help="adb binary (default: $ADB or 'adb')")
    ap.add_argument("--n", type=int, default=20, help="clips per config (default 20)")
    ap.add_argument("--timeout", type=int, default=180, help="per-clip timeout seconds")
    ap.add_argument("configs", nargs="+", help="FLEURS configs (it_it, el_gr, ...) or 'all'")
    args = ap.parse_args()

    adb = Adb(args.adb or __import__("os").environ.get("ADB", "adb"), args.serial)
    wanted = sorted(PLAN) if "all" in args.configs else args.configs
    for c in wanted:
        if c not in PLAN:
            sys.exit(f"unknown config {c}; known: {' '.join(sorted(PLAN))}")

    out_dir = EVAL / "results" / "tinyasr-app"
    out_dir.mkdir(parents=True, exist_ok=True)
    stamp = time.strftime("%Y%m%d-%H%M%S")
    summary_path = out_dir / "app-summary.txt"

    adb.shell(f"am start -n {PKG}/com.antivocale.app.MainActivity")
    time.sleep(2)

    for config in wanted:
        lang, packs = PLAN[config]
        entries = json.loads((EVAL / ".fleurs_cache" / "work" / config / "manifest.json").read_text())[: args.n]
        for pack in packs:
            print(f"== {config} lang={lang} pack={pack} n={len(entries)}", flush=True)
            isolate_pack(adb, pack, lang)
            pack_path = ensure_pack(adb, pack)
            adb.spi("set", key="backend", value="tinyasr")
            adb.spi("set", key="sherpa_path", entry="tinyasr", value=pack_path)
            adb.spi("set", key="language", value=lang)
            rows_path = out_dir / f"app-{config}-{pack}-{stamp}.csv"
            wers, cers = [], []
            with rows_path.open("w", newline="") as fh:
                out = csv.writer(fh)
                out.writerow(["config", "lang", "pack", "clip", "taskId", "status",
                              "foundVia", "loadedPack", "wer", "cer", "empty"])
                for i, e in enumerate(entries):
                    token = search_token(e["ref"])
                    dev = f"fleurs_{config}_{i:02d}.wav"
                    path = stage_clip(adb, Path(e["wav"]), dev)
                    task_id = f"app-{config}-{pack}-{i:02d}-{int(time.time())}"
                    mark(adb, task_id)
                    adb.shell(f"cmd deviceidle tempwhitelist -d 120000 {PKG}")
                    rep = adb.spi("transcribe_file", value=path)
                    if rep.get("outcome") != "Started":
                        out.writerow([config, lang, pack, i, "", rep.get("outcome"), "-", "", "", "", ""])
                        wers.append(float("nan")); cers.append(float("nan"))
                        continue
                    kind, line = completion_after_marker(adb, task_id, args.timeout)
                    loaded = loaded_pack_after_marker(adb, task_id)
                    if loaded and loaded != pack:
                        raise RuntimeError(
                            f"app loaded pack '{loaded}' while measuring '{pack}' "
                            f"(clip {i}, {config}): the isolation protocol broke")
                    row, via = find_row(adb, rep.get("taskId", ""), token)
                    if row is None:
                        dbrow = pull_db_row(adb, rep.get("taskId", ""))
                        if dbrow is not None:
                            row, via = dbrow, "db"
                    if row is None or kind == "error":
                        status = row.get("status") if row else kind
                        out.writerow([config, lang, pack, i, rep.get("taskId", ""), status, via, loaded, "", "", ""])
                        wers.append(1.0); cers.append(1.0)
                    else:
                        hyp = row.get("result") or ""
                        r = normalize_it(e["ref"])
                        h = normalize_it(hyp)
                        w = wer(r.split(), h.split())
                        c = cer(r, h)
                        out.writerow([config, lang, pack, i, rep.get("taskId", ""),
                                      row.get("status"), via, loaded, round(w, 4), round(c, 4),
                                      int(not h.strip())])
                        wers.append(w); cers.append(c)
                    adb.shell(f"run-as {PKG} rm {STAGE_DIR}/{dev}")
                    print(f"  clip {i}: {kind} via={via}", flush=True)
            good = [w for w in wers if w == w]
            line = (f"{config} {lang} {pack} n={len(entries)}: "
                    f"WER {100*mean(good):.1f} CER {100*mean(c for c, w in zip(cers, wers) if w == w):.1f} "
                    f"failed={len(wers)-len(good)}")
            print(line, flush=True)
            with summary_path.open("a") as fh:
                fh.write(line + "\n")


if __name__ == "__main__":
    main()
