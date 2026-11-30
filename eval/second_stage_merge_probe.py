"""TASK-1060.8 probe: the second-stage centroid merge, eval-only.

After the shipped pipeline (cluster at AUTO_THRESHOLD, absorb at the
shipped floor+gate), repeatedly merge the two clusters whose normalized
centroids are closest, while that distance stays <= D. Sweeps D and
scores each step against the 2-voice content truth (fagioli) and against
the pyannote references (the other two real files, regression).
Standalone: imports nothing from diarization_windowed's CLI.
"""
import json, sys
from pathlib import Path
import numpy as np
sys.path.insert(0, str(Path(__file__).parent))
from diarization_windowed import absorb_small, compare, ref_segments

SPIKE = Path(__file__).parent / "diarization-spike"
AUTO_THRESHOLD = 0.8
FLOOR, FRACTION, MIN_S, MAXD = 30.0, 0.02, 10.0, 0.45

def norm_centroids(emb, labels):
    out = {}
    for k in set(labels.tolist()):
        c = emb[labels == k].mean(axis=0)
        n = np.linalg.norm(c)
        out[k] = c / n if n > 0 else c
    return out

def stage2(emb, labels, dur, D):
    """Merge closest-centroid cluster pairs while dist <= D. Greedy, one pair
    at a time; relabels to the larger cluster's id."""
    labels = labels.copy()
    while True:
        cent = norm_centroids(emb, labels)
        keys = sorted(cent)
        best = (2.0, None, None)
        for i, a in enumerate(keys):
            for b in keys[i + 1:]:
                d = float(1.0 - float(np.dot(cent[a], cent[b])))
                if d < best[0]:
                    best = (d, a, b)
        if best[1] is None or best[0] > D:
            return labels
        a, b = best[1], best[2]
        wa = int((labels == a).sum()); wb = int((labels == b).sum())
        keep, gone = (a, b) if wa >= wb else (b, a)
        labels[labels == gone] = keep

def run(ppath, ref, truth=None, Ds=(0.0, 0.10, 0.15, 0.20, 0.22, 0.25, 0.30, 0.35)):
    import sherpa_onnx
    pc = json.loads(Path(ppath).read_text())
    emb = np.asarray([p["emb"] for p in pc["pieces"]], dtype=np.float32)
    dur = [p["end"] - p["start"] for p in pc["pieces"]]
    labels = sherpa_onnx.FastClustering(
        sherpa_onnx.FastClusteringConfig(num_clusters=-1, threshold=AUTO_THRESHOLD))(emb)
    floor = min(FLOOR, max(MIN_S, FRACTION * sum(dur)))
    labels, _, _ = absorb_small(labels, dur, emb, floor, MAXD)
    base_ids = len(set(labels.tolist()) - {-1})
    stem = Path(pc["file"]).stem
    refo = json.loads((SPIKE / "reference" / f"{stem}.json").read_text())
    for D in Ds:
        lab2 = stage2(emb, labels, dur, D)
        ids = len(set(lab2.tolist()) - {-1})
        hyp = [(p["start"], p["end"], int(l)) for p, l in zip(pc["pieces"], lab2)]
        r_ref = compare(ref_segments(refo), hyp, refo["summary"]["audio_s"])
        row = {"D": D, "ids": ids, "agr_ref": round(r_ref["agreement"], 3),
               "cov_ref": round(r_ref["coverage"], 3),
               "merges_ref": r_ref["merges"], "splits_ref": r_ref["splits"]}
        if truth:
            r_t = compare(ref_segments(truth), hyp, truth["summary"]["audio_s"])
            row.update(agr_truth=round(r_t["agreement"], 3),
                       cov_truth=round(r_t["coverage"], 3),
                       merges_truth=r_t["merges"], splits_truth=r_t["splits"])
        print(json.dumps(row), flush=True)

if __name__ == "__main__":
    # Pinned desktop expectations at the SHIPPED gate 0.22 (TASK-1060.8
    # recalibration, 2026-11-30): fagioli renders 3 fragments (the 0.236
    # within-voice merge is refused; graceful vs the device cross-voice
    # 0.242 that forced the tighter gate), processo 2, panel 5. If a future
    # drift changes these three numbers, the device calibration question
    # reopens: read TASK-1060.8 comments #12-#14 first.
    truth = json.loads(Path("/tmp/truth2/intervista-fagioli-2009.json").read_text())
    print("== fagioli (vs 2-voice truth + pyannote reference) ==")
    run(SPIKE / "real-pieces/intervista-fagioli-2009.w10.p3.pieces.json",
        None, truth=truth)
    for name in ("processo-de-lorenzo-1997.w10.p3.pieces.json",
                 "panel-chiesa-pedofilia.w10.p3.pieces.json"):
        p = SPIKE / "real-pieces" / name
        if p.exists():
            print(f"== {name} (regression, vs pyannote reference) ==")
            run(p, None)
