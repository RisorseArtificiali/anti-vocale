#!/usr/bin/env python3
"""TASK-1093 results aggregator: reads the four legs' outputs and prints the
report tables (fagioli summary + noisy aggregate + per-language FLEURS matrix
+ per-leg RTF/wall). Pure read side; nothing here feeds back into the bench.
"""
import csv
import json
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from audio_loader import load_audio  # noqa: E402

EVAL = Path(__file__).resolve().parent.parent
RES = EVAL / "results"
LOG = EVAL / "scripts_1093"
LEGS = ["parakeet", "parakeet_perchannel", "fluid_speech_pro", "rumble_int8"]
STAMP = "20261201"

# The FLEURS JSON rows carry NO language label: the runner's --langs order is
# the only mapping, so parse it from run_bench.sh (single source; a hardcoded
# copy here already mislabeled rows once during TASK-1093).
_m = re.search(r'^LANGS="([^"]+)"', (LOG / "run_bench.sh").read_text(), re.M)
CONFIG_ORDER = tuple(c for c in _m.group(1).split(",") if c)
FLEURS_DISPLAY = ("it_it", "de_de", "fr_fr", "es_419", "pt_br", "nl_nl", "pl_pl",
                  "ru_ru", "uk_ua", "tr_tr", "en_us", "el_gr", "vi_vn", "ko_kr",
                  "cmn_hans_cn", "fi_fi", "fa_ir", "ar_eg", "he_il", "bg_bg",
                  "hr_hr", "cs_cz", "da_dk", "et_ee", "hu_hu", "lv_lv", "lt_lt",
                  "mt_mt", "sk_sk", "sl_si", "sv_se", "ro_ro")

# fagioli total audio seconds (same clips for every leg).
AUDIO_S = {}
for p in sorted((EVAL / "clips").iterdir()):
    if p.suffix.lower() in {".opus", ".m4a", ".mp3", ".wav", ".flac", ".ogg", ".wma"}:
        AUDIO_S[p.stem] = len(load_audio(str(p), sample_rate=16000)) / 16000
FAGIOLI_AUDIO_S = sum(AUDIO_S.values())

print(f"fagioli set: {len(AUDIO_S)} clips, {FAGIOLI_AUDIO_S:.1f}s audio total\n")

# ── fagioli: latest per-clip CSV per leg ────────────────────────────────────
print("== fagioli (11 real voice messages, run_baseline normalization) ==")
fagioli = {}
for leg in LEGS:
    csvs = sorted(RES.glob("per_clip_*.csv"))
    # each leg ran once; take the CSV whose rows carry this backend
    for c in reversed(csvs):
        rows = list(csv.DictReader(c.open()))
        # Filter by the backend column: a CSV may mix backends and
        # rows[0] alone would average a stranger's rows into the leg.
        leg_rows = [r for r in rows if r["backend"] == leg]
        if leg_rows:
            wers = [float(r["wer"]) for r in leg_rows]
            cers = [float(r["cer"]) for r in leg_rows]
            dec = sum(float(r["decode_s"]) for r in leg_rows)
            loops = sum(int(r["has_loop"]) for r in leg_rows)
            fagioli[leg] = {"n": len(leg_rows), "wer": 100 * sum(wers) / len(wers),
                            "cer": 100 * sum(cers) / len(cers),
                            "loops": loops, "decode_s": dec,
                            "rtf": dec / FAGIOLI_AUDIO_S, "csv": c.name}
            break
for leg, f in fagioli.items():
    print(f"  {leg:22s} WER {f['wer']:5.2f}%  CER {f['cer']:5.2f}%  "
          f"loops {f['loops']}/{f['n']}  decode {f['decode_s']:.1f}s "
          f"RTF {f['rtf']:.3f}  ({f['csv']})")

# ── noisy aggregate ─────────────────────────────────────────────────────────
print("\n== noisy synthetic set (24 clips: 4 speakers x pink/white x SNR 0/5/10) ==")
for leg in LEGS:
    p = LOG / f"noisy_{leg}.log"
    if not p.is_file():
        print(f"  {leg}: MISSING"); continue
    m = re.search(r"WER ([\d.]+)%.*?audio ([\d.]+)s decode ([\d.]+)s RTF ([\d.]+)",
                  p.read_text())
    if m:
        print(f"  {leg:22s} WER {float(m.group(1)):5.2f}%  audio {m.group(2)}s "
              f"decode {m.group(3)}s RTF {m.group(4)}")

# ── FLEURS matrix ───────────────────────────────────────────────────────────
print("\n== FLEURS 40-clip slices per language (jiwer normalization; "
      "comparable within fleurs_bench only) ==")
fle = {}
for leg in LEGS:
    p = RES / f"fleurs40_{leg}_{STAMP}.json"
    # each JSON is a list of result dicts in the runner's LANGS order
    fle[leg] = json.loads(p.read_text()) if p.is_file() else []

def cell(leg, config):
    # The cmn CER re-runs (done AFTER the CJK_PREFIXES fix) live in sibling
    # _cmn_hans_cn_cer files the main JSONs predate: read them for this
    # cell, or the zh row prints nan and the evidence drops from the table.
    if config == "cmn_hans_cn":
        p2 = RES / f"fleurs40_{leg}_cmn_hans_cn_cer_{STAMP}.json"
        if p2.is_file():
            rows2 = json.loads(p2.read_text())
            return rows2[0] if isinstance(rows2, list) else rows2
    rows = fle[leg]
    if config not in CONFIG_ORDER:
        return None
    idx = CONFIG_ORDER.index(config)
    return rows[idx] if idx < len(rows) else None

print(f"\n  {'config':13s} " + " ".join(f"{l[:12]:>13s}" for l in LEGS))
for config in FLEURS_DISPLAY:
    line = f"  {config:13s} "
    for leg in LEGS:
        r = cell(leg, config)
        if r is None:
            line += f" {'--':>13s}"
        elif config in ("ko_kr", "cmn_hans_cn"):
            line += f" {r.get('cer_stripped', float('nan')):12.2f}C"
        else:
            line += f" {r.get('wer', float('nan')):13.2f}"
    print(line)

print("\n  (C = space-stripped CER for ko/zh; WER elsewhere)")
print("\n== per-leg FLEURS totals ==")
for leg in LEGS:
    rows = fle[leg]
    if not rows:
        print(f"  {leg}: MISSING"); continue
    audio = sum(r.get("audio_s", 0) for r in rows)
    wall = sum(r.get("wall_s", 0) for r in rows)
    rtf = sum(r.get("rtf", 0) * r.get("audio_s", 0) for r in rows) / max(audio, 1)
    print(f"  {leg:22s} {len(rows)} configs  audio {audio/60:.1f}min  "
          f"wall {wall/60:.1f}min  weighted RTF {rtf:.3f}")
