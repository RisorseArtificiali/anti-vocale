#!/usr/bin/env python3
"""TASK-1070 plan step 1: the naming-threshold measurement (AC #1).

Measures where cosine(centroid, enrolled voiceprint) lands when the query
is a TRUE-SPEAKER centroid built the way PieceClustering builds cluster
centroids (normalized sum of already-normalized 3 s piece embeddings,
PieceClustering.kt:1025-1034, normalized at :1075-1080: v / (sqrt(dot) + 1e-9)), against
voiceprints embedded the way SpeakerEnroller enrolls them (one whole
16 kHz mono buffer, one stream, titanet-small), on the fagioli interview:

  A  same speaker:      cosine(speaker centroid, that speaker's voiceprint)
  B  other enrolled:    cosine(speaker centroid, the OTHER true speaker's
                        voiceprint), plus B_mini against the 12 rendered
                        cluster voiceprints (mini/m01..m12)
  C  unenrolled best:   per centroid, the MAX cosine over the solo clips in
                        eval/clips (none of those speakers is in the
                        recording)
  D  control: buckets A/B/C computed against SINGLE 3 s piece embeddings
                        (a per-speaker sample, default 40) instead of
                        centroids, so the centroid-vs-single shift shows
  E  control: enrollment-length sensitivity, one 8 s snippet vs a 24 s
                        concatenation of three snippets per identity

Ground truth: truth/intervista-fagioli-2009.json (2 voices, plain-file
timeline, milliseconds; the TASK-1060.8 content triangulation). Snippet
audio is located in the mp3 by waveform correlation BEFORE any speaker is
assigned: labels.csv timestamps name the intended cue, but the snippet
files were cut from the mp3 at those numeric positions, which the
correlation proves is the plain timeline. A snippet enters enrollment only
when its located 8 s window is one truth voice for at least 70 percent of
its duration; every exclusion is reported with its reason.

Usage (deterministic; no RNG anywhere):
  eval/.venv/bin/python -I eval/naming_threshold_probe.py \
      --max-pieces all
"""
from __future__ import annotations

import argparse
import csv
import hashlib
import json
import sys
import time
from pathlib import Path

import numpy as np
from scipy.signal import correlate

sys.path.insert(0, str(Path(__file__).resolve().parent))
from audio_loader import load_audio  # noqa: E402

RATE = 16_000
MODEL_SHA256 = "ad4a1802485d8b34c722d2a9d04249662f2ece5d28a7a039063ca22f515a789e"
APP_MATCH_THRESHOLD = 0.60  # SpeakerNamer.MATCH_THRESHOLD
MIN_LOCATE_R = 0.98   # waveform match bar for "this snippet is this audio"
MIN_PURITY = 0.70     # one truth voice must cover this share of the 8 s window
SNIPPET_S = 8.0
LOCATE_WINDOW_S = 2.5  # search radius around the nominal cut position


# ---------------------------------------------------------------- helpers

def normalize_app(v: np.ndarray) -> np.ndarray:
    """PieceClustering.normalized: v / (sqrt(dot(v, v)) + 1e-9)."""
    norm = float(np.sqrt(np.dot(v.astype(np.float64), v.astype(np.float64)))) + 1e-9
    return (v / norm).astype(np.float64)


def cosine_app(a: np.ndarray, b: np.ndarray) -> float:
    """SpeakerNamer.cosineSimilarity: dot / (sqrt(normA) * sqrt(normB))."""
    dot = float(np.dot(a, b))
    denom = float(np.sqrt(np.dot(a, a)) * np.sqrt(np.dot(b, b)))
    if denom == 0.0:
        return float("nan")
    return max(-1.0, min(1.0, dot / denom))


def sha256_of(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def best_lag(big: np.ndarray, small: np.ndarray) -> tuple[int, float]:
    """Index and normalized-correlation value of the best valid alignment."""
    if len(big) < len(small):
        return -1, -1.0
    cc = correlate(big, small, mode="valid", method="fft")
    c2 = np.concatenate(([0.0], np.cumsum(big * big)))
    ii = np.arange(len(cc))
    en = np.sqrt(np.maximum(c2[ii + len(small)] - c2[ii], 1e-12))
    r = cc / (en * np.sqrt(np.dot(small, small)))
    k = int(np.argmax(r))
    return k, float(r[k])


class Embedder:
    """The SpeakerEnroller embedding contract on the spike's titanet model."""

    def __init__(self, model: Path, num_threads: int):
        import sherpa_onnx
        self.extractor = sherpa_onnx.SpeakerEmbeddingExtractor(
            sherpa_onnx.SpeakerEmbeddingExtractorConfig(
                model=str(model), num_threads=num_threads))

    def embed(self, samples: np.ndarray) -> np.ndarray | None:
        stream = self.extractor.create_stream()
        stream.accept_waveform(RATE, samples)
        stream.input_finished()
        if not self.extractor.is_ready(stream):
            return None
        return np.asarray(self.extractor.compute(stream), dtype=np.float32)


# ---------------------------------------------------------------- stages

def load_truth(path: Path) -> list[tuple[float, float, int]]:
    data = json.loads(path.read_text())
    if not data.get("segments"):
        raise SystemExit(f"truth {path} has no segments")
    return [(s["start"] / 1000.0, s["end"] / 1000.0, s["speaker"]) for s in data["segments"]]


def truth_share(spans: list[tuple[float, float, int]], a: float, b: float) -> dict[int, float]:
    """Seconds each truth speaker covers of [a, b)."""
    out: dict[int, float] = {}
    for s0, s1, spk in spans:
        lo, hi = max(s0, a), min(s1, b)
        if hi > lo:
            out[spk] = out.get(spk, 0.0) + hi - lo
    return out


def assign_pieces(pieces: list[dict], spans) -> dict[int, list[dict]]:
    """A piece belongs to the speaker whose span contains its center."""
    by_spk: dict[int, list[dict]] = {}
    for p in pieces:
        c = (p["start"] + p["end"]) / 2.0
        hit = next((spk for s0, s1, spk in spans if s0 <= c < s1), None)
        if hit is not None:
            by_spk.setdefault(hit, []).append(p)
    for lst in by_spk.values():
        lst.sort(key=lambda p: p["start"])
    return by_spk


def centroid_of(pieces: list[dict]) -> np.ndarray | None:
    # Review F2: a truth speaker with no assigned pieces is a reported
    # exclusion, never an IndexError.
    if not pieces:
        return None
    total = np.zeros(len(pieces[0]["emb"]), dtype=np.float64)
    for p in pieces:
        total += np.asarray(p["emb"], dtype=np.float64)
    return normalize_app(total)


def locate_in_mp3(mp3: np.ndarray, samples: np.ndarray, nominal_start: float,
                  search: str = "window") -> tuple[float, float, str]:
    """Locate `samples` near nominal_start (or over the whole file)."""
    if search == "window":
        w = LOCATE_WINDOW_S
        a = max(int((nominal_start - w) * RATE), 0)
        b = min(int((nominal_start + SNIPPET_S + w) * RATE), len(mp3))
        k, r = best_lag(mp3[a:b], samples)
        if k >= 0 and r >= MIN_LOCATE_R:
            return (a + k) / RATE, r, "window"
    # Full-hour fallback at 2 kHz, then refine at 16 kHz near the coarse peak.
    coarse_audio = load_audio_2k()
    coarse_snip = resample_to_2k(samples)
    k2, r2 = best_lag(coarse_audio, coarse_snip)
    if k2 < 0:
        return -1.0, max(r2 if search == "window" else 0.0, 0.0), "not-found"
    coarse_t = k2 / 2000.0
    a = max(int((coarse_t - 1.0) * RATE), 0)
    b = min(int((coarse_t + SNIPPET_S + 1.0) * RATE), len(mp3))
    k3, r3 = best_lag(mp3[a:b], samples)
    if k3 >= 0 and r3 >= MIN_LOCATE_R:
        return (a + k3) / RATE, r3, "full-hour"
    return (-1.0, max(r3, r2 if search == "window" else 0.0), "not-found")


_MP3_2K: list[np.ndarray] = []


def load_audio_2k() -> np.ndarray:
    if not _MP3_2K:
        _MP3_2K.append(load_audio(_ARGS.audio, 2000).astype(np.float64))
    return _MP3_2K[0]


def resample_to_2k(samples: np.ndarray) -> np.ndarray:
    """Cheap 8:1 average decimation of a 16 kHz buffer for coarse search."""
    n = (len(samples) // 8) * 8
    return samples[:n].reshape(-1, 8).mean(axis=1).astype(np.float64)


def evenly_spaced(items: list, count: int | None) -> list:
    if count is None or count >= len(items):
        return list(items)
    # Review F3: count == 1 would divide by zero below; one sample is
    # the first item.
    if count <= 1:
        return [items[0]]
    idx = sorted({round(i * (len(items) - 1) / (count - 1)) for i in range(count)})
    return [items[i] for i in idx]


# ---------------------------------------------------------------- buckets

def dist_row(pairs: list[tuple[str, str, float]], threshold_side: str) -> dict:
    vals = [c for _, _, c in pairs]
    if not vals:
        return {"n": 0}
    a = np.array(vals)
    row = {
        "n": len(vals),
        "min": float(a.min()), "p25": float(np.percentile(a, 25)),
        "median": float(np.percentile(a, 50)),
        "p95": float(np.percentile(a, 95)), "max": float(a.max()),
    }
    if threshold_side == "below":
        row["count_below_0.60"] = int((a < APP_MATCH_THRESHOLD).sum())
    else:
        row["count_above_0.60"] = int((a >= APP_MATCH_THRESHOLD).sum())
    row["pairs"] = [{"query": q, "against": v, "cosine": c} for q, v, c in pairs]
    return row


def fmt(row: dict, name: str) -> str:
    if row.get("n", 0) == 0:
        return f"{name:<18} n=0"
    side = row.get("count_below_0.60", row.get("count_above_0.60", 0))
    return (f"{name:<18} n={row['n']:>4}  min={row['min']:.4f}  p25={row['p25']:.4f}  "
            f"median={row['median']:.4f}  p95={row['p95']:.4f}  max={row['max']:.4f}  "
            f"{'<' if 'count_below_0.60' in row else '>='}0.60: {side}/{row['n']}")


# ---------------------------------------------------------------- main

def parse_args(argv=None) -> argparse.Namespace:
    root = Path(__file__).resolve().parent.parent
    d = root / "eval/diarization-spike"
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--models", type=Path, default=d / "models")
    p.add_argument("--model-file", type=Path, default=d / "models/titanet-small.onnx")
    p.add_argument("--pieces", type=Path, default=d / "real-pieces/intervista-fagioli-2009.w10.p3.pieces.json")
    p.add_argument("--truth", type=Path, default=d / "truth/intervista-fagioli-2009.json")
    p.add_argument("--audio", type=Path, default=d / "audio/intervista-fagioli-2009.mp3")
    p.add_argument("--snippets-dir", type=Path, default=Path.home() / "Desktop/fagioli-labeling/snippets")
    p.add_argument("--labels", type=Path, default=Path.home() / "Desktop/fagioli-labeling/labels.csv")
    p.add_argument("--mini-dir", type=Path, default=Path.home() / "Desktop/fagioli-labeling/mini")
    p.add_argument("--clips-dir", type=Path, default=root / "eval/clips")
    p.add_argument("--out", type=Path, default=d / "naming-threshold-probe.json")
    p.add_argument("--max-pieces", default="all",
                   help="cap pieces per speaker for centroids and the D sample (evenly spaced); 'all' or an int")
    p.add_argument("--sample-pieces", type=int, default=40, help="bucket D pieces per speaker")
    p.add_argument("--threads", type=int, default=2)
    return p.parse_args(argv)


_ARGS = None


def main(argv=None) -> int:
    global _ARGS
    _ARGS = args = parse_args(argv)
    t0 = time.monotonic()

    sha = sha256_of(args.model_file)
    if sha != MODEL_SHA256:
        raise SystemExit(f"model sha256 mismatch: {sha} != {MODEL_SHA256}")
    print(f"model sha256 ok: {sha}")

    spans = load_truth(args.truth)
    speakers = sorted({spk for _, _, spk in spans})
    print(f"truth: {len(spans)} spans, speakers {speakers}")

    piece_data = json.loads(args.pieces.read_text())
    pieces = piece_data["pieces"]
    by_spk = assign_pieces(pieces, spans)
    max_pieces = None if args.max_pieces == "all" else int(args.max_pieces)
    centroids, piece_sample = {}, {}
    for spk in speakers:
        lst = evenly_spaced(by_spk.get(spk, []), max_pieces)
        centroids[spk] = centroid_of(lst)
        piece_sample[spk] = evenly_spaced(lst, args.sample_pieces)
        print(f"speaker {spk}: {len(by_spk.get(spk, []))} pieces assigned"
              + (f" (capped to {len(lst)})" if max_pieces else "")
              + f"; D sample {len(piece_sample[spk])}")

    embedder = Embedder(args.model_file, args.threads)
    mp3 = load_audio(args.audio, RATE).astype(np.float64)
    print(f"mp3 loaded: {len(mp3) / RATE:.1f} s")

    # ---- snippet location + true-speaker assignment (positives)
    rows = list(csv.DictReader(open(args.labels)))
    usable: dict[int, list[dict]] = {spk: [] for spk in speakers}
    exclusions, mapping = [], []
    for r in rows:
        name, T = r["file"], float(r["timestamp_sec"])
        path = args.snippets_dir / name
        try:
            samples = load_audio(path, RATE)
        except Exception as e:  # decode failure: named, skipped
            exclusions.append({"file": name, "reason": f"decode: {e}"})
            continue
        t0s, r_val, how = locate_in_mp3(mp3, samples.astype(np.float64), T - 1.0)
        if t0s < 0:
            exclusions.append({"file": name, "reason": f"not located in mp3 (best r={r_val:.3f})"})
            continue
        share = truth_share(spans, t0s, t0s + SNIPPET_S)
        maj = max(share, key=share.get) if share else None
        purity = (share.get(maj, 0.0) / SNIPPET_S) if maj is not None else 0.0
        rec = {"file": name, "timestamp_sec": T, "located_start_s": round(t0s, 3),
               "locate_r": round(r_val, 4), "method": how, "truth_share": share,
               "majority": maj, "purity": round(purity, 3)}
        mapping.append(rec)
        if maj is None:
            exclusions.append({"file": name, "reason": f"no truth coverage at {t0s:.1f}s"})
        elif purity < MIN_PURITY:
            exclusions.append({"file": name, "reason": f"purity {purity:.2f} < {MIN_PURITY}"})
        else:
            usable[maj].append(rec)
    for spk in speakers:
        usable[spk].sort(key=lambda x: x["located_start_s"])
    print("snippet mapping: " + ", ".join(f"spk{spk}={len(usable[spk])}" for spk in speakers)
          + f"; excluded {len(exclusions)}")
    for e in exclusions:
        print(f"  excluded {e['file']}: {e['reason']}")

    # ---- voiceprints: snippets (positives), minis, clips (negatives)
    vp_snippet = {}
    for spk in speakers:
        for rec in usable[spk]:
            v = embedder.embed(load_audio(args.snippets_dir / rec["file"], RATE))
            if v is None:
                e = {"file": rec["file"], "reason": "extractor not ready (8 s)"}
                exclusions.append(e)
                print(f"  excluded {e['file']}: {e['reason']}")
                continue
            vp_snippet[rec["file"]] = v
    for spk in speakers:
        usable[spk] = [r for r in usable[spk] if r["file"] in vp_snippet]

    vp_mini, mini_map = {}, []
    for path in sorted(args.mini_dir.glob("m*.wav")):
        samples = load_audio(path, RATE)
        v = embedder.embed(samples)
        if v is None:
            mini_map.append({"file": path.name, "reason": "extractor not ready"})
            continue
        vp_mini[path.name] = v
        t0s, r_val, how = locate_in_mp3(mp3, samples.astype(np.float64), 0.0, search="full")
        entry = {"file": path.name, "located_start_s": round(t0s, 3) if t0s >= 0 else None,
                 "locate_r": round(r_val, 4), "method": how}
        if t0s >= 0:
            # Review F4: minis are arbitrary-length rendered clips; purity
            # must span the clip's real duration, not the 8 s snippet window.
            share = truth_share(spans, t0s, t0s + len(samples) / RATE)
            maj = max(share, key=share.get) if share else None
            entry["truth_share"], entry["majority"] = share, maj
            entry["purity"] = round((share.get(maj, 0.0) / SNIPPET_S) if maj is not None else 0.0, 3)
        mini_map.append(entry)
    print(f"mini voiceprints: {len(vp_mini)}/12")

    vp_clip, clip_fail = {}, []
    for path in sorted(args.clips_dir.iterdir()):
        if path.is_dir():
            continue
        try:
            v = embedder.embed(load_audio(path, RATE))
        except Exception as e:
            clip_fail.append({"file": path.name, "reason": f"decode: {e}"})
            continue
        if v is None:
            clip_fail.append({"file": path.name, "reason": "extractor not ready"})
            continue
        vp_clip[path.name] = v
    print(f"negative voiceprints: {len(vp_clip)} embedded, {len(clip_fail)} failed")
    for f in clip_fail:
        print(f"  clip failed {f['file']}: {f['reason']}")

    # ---- E: canonical 8 s (top purity) and 24 s (top-3 purity concat) enrollments
    enroll: dict[int, dict[str, np.ndarray | None]] = {spk: {} for spk in speakers}
    for spk in speakers:
        ranked = sorted(usable[spk], key=lambda x: (-x["purity"], x["located_start_s"]))
        pick8 = ranked[0]["file"] if ranked else None
        pick24 = [r["file"] for r in ranked[:3]]
        e8 = embedder.embed(load_audio(args.snippets_dir / pick8, RATE)) if pick8 else None
        e24 = None
        if len(pick24) == 3:
            buf = np.concatenate([load_audio(args.snippets_dir / f, RATE) for f in pick24])
            e24 = embedder.embed(buf)
        enroll[spk] = {"pick8": pick8, "pick24": pick24, "vp8": e8, "vp24": e24}
        print(f"speaker {spk}: 8 s from {pick8}; 24 s from {pick24} ({'ok' if e24 is not None else 'SKIPPED'})")

    clip_names = sorted(vp_clip)

    def bucket_rows() -> dict[str, dict]:
        rows_out = {}
        # A: same speaker (centroid side)
        a_can, a_all = [], []
        for spk in speakers:
            q = f"centroid_spk{spk}"
            if enroll[spk]["vp8"] is not None:
                a_can.append((q, f"8s:{enroll[spk]['pick8']}", cosine_app(centroids[spk], enroll[spk]["vp8"])))
            for rec in usable[spk]:
                a_all.append((q, f"8s:{rec['file']}", cosine_app(centroids[spk], vp_snippet[rec["file"]])))
        rows_out["A_8s_canonical"] = dist_row(a_can, "below")
        rows_out["A_8s_all"] = dist_row(a_all, "below")
        # B: the other true speaker
        b_can, b_all = [], []
        for spk in speakers:
            other = [s for s in speakers if s != spk]
            q = f"centroid_spk{spk}"
            for o in other:
                if enroll[o]["vp8"] is not None:
                    b_can.append((q, f"8s:{enroll[o]['pick8']}", cosine_app(centroids[spk], enroll[o]["vp8"])))
                for rec in usable[o]:
                    b_all.append((q, f"8s:{rec['file']}", cosine_app(centroids[spk], vp_snippet[rec["file"]])))
        rows_out["B_8s_canonical"] = dist_row(b_can, "above")
        rows_out["B_8s_all"] = dist_row(b_all, "above")
        # B-mini: rendered-cluster voiceprints, split by the mini's mapped voice
        bm, bm_same, bm_diff, bm_unmapped = [], [], [], []
        mini_voice = {m["file"]: m.get("majority") if m.get("purity", 0) >= MIN_PURITY else None for m in mini_map}
        for spk in speakers:
            q = f"centroid_spk{spk}"
            for name, v in vp_mini.items():
                c = cosine_app(centroids[spk], v)
                pair = (q, f"mini:{name}", c)
                bm.append(pair)
                if mini_voice.get(name) is None:
                    bm_unmapped.append(pair)
                elif mini_voice[name] == spk:
                    bm_same.append(pair)
                else:
                    bm_diff.append(pair)
        rows_out["B_mini_all"] = dist_row(bm, "above")
        rows_out["B_mini_same_voice"] = dist_row(bm_same, "above")
        rows_out["B_mini_other_voice"] = dist_row(bm_diff, "above")
        rows_out["B_mini_unmapped"] = dist_row(bm_unmapped, "above")
        # C: unenrolled clips
        c_all, c_best = [], []
        for spk in speakers:
            q = f"centroid_spk{spk}"
            per = [(q, f"clip:{n}", cosine_app(centroids[spk], vp_clip[n])) for n in clip_names]
            c_all.extend(per)
            if per:
                c_best.append(max(per, key=lambda t: t[2]))
        rows_out["C_all"] = dist_row(c_all, "above")
        rows_out["C_best"] = dist_row(c_best, "above")
        # E: enrollment length
        e_a, e_b = [], []
        for spk in speakers:
            other = [s for s in speakers if s != spk]
            if enroll[spk]["vp24"] is not None:
                e_a.append((f"centroid_spk{spk}", "24s:own", cosine_app(centroids[spk], enroll[spk]["vp24"])))
            for o in other:
                if enroll[o]["vp24"] is not None:
                    e_b.append((f"centroid_spk{spk}", f"24s:spk{o}", cosine_app(centroids[spk], enroll[o]["vp24"])))
        rows_out["E_A_24s"] = dist_row(e_a, "below")
        rows_out["E_B_24s"] = dist_row(e_b, "above")
        # D: single 3 s piece embeddings instead of centroids
        for tag, key8, key24 in (("D_A", "own", "own"), ("D_B", "other", "other")):
            d8, d24 = [], []
            for spk in speakers:
                others = [s for s in speakers if s != spk]
                own8, own24 = enroll[spk]["vp8"], enroll[spk]["vp24"]
                oth8 = next((enroll[o]["vp8"] for o in others if enroll[o]["vp8"] is not None), None)
                oth24 = next((enroll[o]["vp24"] for o in others if enroll[o]["vp24"] is not None), None)
                for p in piece_sample[spk]:
                    v = np.asarray(p["emb"], dtype=np.float64)
                    q = f"piece_spk{spk}@{p['start']:.1f}s"
                    if tag == "D_A":
                        if own8 is not None:
                            d8.append((q, "8s:own", cosine_app(v, own8)))
                        if own24 is not None:
                            d24.append((q, "24s:own", cosine_app(v, own24)))
                    else:
                        if oth8 is not None:
                            d8.append((q, "8s:other", cosine_app(v, oth8)))
                        if oth24 is not None:
                            d24.append((q, "24s:other", cosine_app(v, oth24)))
            rows_out[f"{tag}_8s"] = dist_row(d8, "below" if tag == "D_A" else "above")
            rows_out[f"{tag}_24s"] = dist_row(d24, "below" if tag == "D_A" else "above")
        dc_all, dc_best = [], []
        for spk in speakers:
            for p in piece_sample[spk]:
                v = np.asarray(p["emb"], dtype=np.float64)
                q = f"piece_spk{spk}@{p['start']:.1f}s"
                per = [(q, f"clip:{n}", cosine_app(v, vp_clip[n])) for n in clip_names]
                dc_all.extend(per)
                if per:
                    dc_best.append(max(per, key=lambda t: t[2]))
        rows_out["D_C_all"] = dist_row(dc_all, "above")
        rows_out["D_C_best"] = dist_row(dc_best, "above")
        # X: the cross-voice centroid pair itself (prior signal: device
        # centroid-centroid cross cosine distance ~0.242, within ~0.172)
        if len(speakers) == 2:
            rows_out["X_centroid_pair"] = dist_row(
                [(f"centroid_spk{speakers[0]}", f"centroid_spk{speakers[1]}",
                  cosine_app(centroids[speakers[0]], centroids[speakers[1]]))], "above")
        return rows_out

    rows_out = bucket_rows()

    print(f"\nnaming-threshold probe (threshold {APP_MATCH_THRESHOLD}, "
          f"{time.monotonic() - t0:.0f} s runtime)")
    for name in ("A_8s_canonical", "A_8s_all", "B_8s_canonical", "B_8s_all",
                 "B_mini_all", "B_mini_same_voice", "B_mini_other_voice", "B_mini_unmapped",
                 "C_all", "C_best", "E_A_24s", "E_B_24s",
                 "D_A_8s", "D_A_24s", "D_B_8s", "D_B_24s", "D_C_all", "D_C_best",
                 "X_centroid_pair"):
        if name in rows_out:
            print("  " + fmt(rows_out[name], name))

    meta = {
        "model_path": str(args.model_file), "model_sha256": sha,
        "app_match_threshold": APP_MATCH_THRESHOLD,
        "sherpa_onnx_version": __import__("sherpa_onnx").__version__,
        "numpy_version": np.__version__,
        "args": {k: str(v) for k, v in vars(args).items()},
        "min_locate_r": MIN_LOCATE_R, "min_purity": MIN_PURITY,
        "truth_spans": len(spans), "speakers": speakers,
        "piece_assignment": {str(s): len(by_spk.get(s, [])) for s in speakers}
                            | {"unassigned": len(pieces) - sum(len(v) for v in by_spk.values())},
        "piece_centroid_counts": {str(s): (len(evenly_spaced(by_spk.get(s, []), max_pieces))) for s in speakers},
        "snippet_mapping": mapping, "exclusions": exclusions,
        "mini_mapping": mini_map, "clip_failures": clip_fail,
        "enrollment": {str(s): {"pick8": enroll[s]["pick8"], "pick24": enroll[s]["pick24"]} for s in speakers},
        "runtime_s": round(time.monotonic() - t0, 1),
        "notes": [
            "truth spans are milliseconds on the plain-file timeline; snippet audio was located by waveform correlation (labels.csv timestamps name cue-time content, the cut audio sits at the same numeric plain-file position)",
            "positives enroll through the SpeakerEnroller contract: whole buffer, one stream, 16 kHz mono",
            "minis are same-recording rendered clusters; their same/other split is post-hoc from the located window",
            "optional panel-chiesa-pedofilia depth not run: truth/ has no per-span truth file for it",
        ],
    }
    out = {"metadata": meta, "buckets": rows_out}
    args.out.write_text(json.dumps(out, indent=1, sort_keys=True) + "\n")
    print(f"\nwrote {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
