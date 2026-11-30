"""TASK-1085 adopted next action: stage-2 merge + UNKNOWN re-assignment,
measured explicitly at FULL coverage with the same cue-weighted metric the
community-1 bench used (majority cluster->voice map, then correct-truth-time
fraction). This produces the number the pre-agreed port gate actually needed:
today's 0.794 was the SHIPPED pipeline over its labeled subset, not stage-2.

Also: absolute correct seconds on both engines, and the window-straddle flip
check Fable asked for (pieces spanning a truth turn boundary vs pieces inside
one truth voice: if straddling pieces agree visibly less, window straddle is
a direct flip cause and the fix is finer segmentation, not post-processing).

Usage: python3 stage2_full_coverage.py
"""
import json
import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).parent))
from second_stage_merge_probe import SPIKE, stage2  # noqa: E402
from diarization_windowed import absorb_small  # noqa: E402

AUTO_THRESHOLD = 0.8
FLOOR, FRACTION, MIN_S, MAXD = 30.0, 0.02, 10.0, 0.45
TRUTH = "/tmp/truth2/intervista-fagioli-2009.json"
D = 0.25


def load(path):
    pc = json.loads(Path(path).read_text())
    emb = np.asarray([p["emb"] for p in pc["pieces"]], dtype=np.float32)
    spans = [(p["start"], p["end"]) for p in pc["pieces"]]
    return pc, emb, spans


def cluster_labels(emb, dur):
    import sherpa_onnx
    labels = sherpa_onnx.FastClustering(
        sherpa_onnx.FastClusteringConfig(num_clusters=-1, threshold=AUTO_THRESHOLD))(emb)
    floor = min(FLOOR, max(MIN_S, FRACTION * sum(dur)))
    labels, _, _ = absorb_small(labels, dur, emb, floor, MAXD)
    return labels


def norm_centroids(emb, labels):
    out = {}
    for k in set(labels.tolist()):
        if k == -1:
            continue
        c = emb[labels == k].mean(axis=0)
        n = np.linalg.norm(c)
        out[k] = c / n if n > 0 else c
    return out


def score(truth_segs, spans, voice_of_piece, name):
    """Cue-duration-weighted agreement over ALL truth time (the c1 metric):
    each truth segment's voice is compared with the mapped voice of the piece
    with maximal overlap. Returns (agr, correct_s, total_s)."""
    ok = tot = 0.0
    for seg in truth_segs:
        s, e, who = seg["start"] / 1000.0, seg["end"] / 1000.0, seg["speaker"]
        best, bov = None, 0.0
        for i, (ps, pe) in enumerate(spans):
            o = min(e, pe) - max(s, ps)
            if o > bov:
                best, bov = voice_of_piece(i), o
        if best is None:
            continue
        tot += e - s
        ok += (e - s) if best == who else 0.0
    print(f"  {name:34s} agr {ok/max(1,tot):.3f}  correct {ok:6.0f}s / {tot:.0f}s")
    return ok, tot


def straddle_check(truth_segs, spans, voice_of_piece):
    """Pieces spanning a truth voice-change boundary vs pieces fully inside
    one voice: agreement rate of each group. Fable's suspected flip cause."""
    boundaries = []
    for a, b in zip(truth_segs, truth_segs[1:]):
        if a["speaker"] != b["speaker"]:
            boundaries.append(b["start"] / 1000.0)
    strad_ok = strad_n = inside_ok = inside_n = 0
    for i, (ps, pe) in enumerate(spans):
        v = voice_of_piece(i)
        if v is None:
            continue
        hits = [b for b in boundaries if ps < b < pe]
        # which truth voice dominates this piece?
        votes = {}
        for seg in truth_segs:
            o = min(pe, seg["end"] / 1000.0) - max(ps, seg["start"] / 1000.0)
            if o > 0:
                votes[seg["speaker"]] = votes.get(seg["speaker"], 0.0) + o
        if not votes:
            continue
        dom = max(votes, key=votes.get)
        if len(hits) and len(votes) > 1:
            strad_n += 1
            strad_ok += v == dom
        else:
            inside_n += 1
            inside_ok += v == dom
    if strad_n or inside_n:
        print(f"  straddling pieces: {strad_ok}/{strad_n} agree "
              f"({strad_ok/max(1,strad_n):.2f}) vs inside {inside_ok}/{inside_n} "
              f"({inside_ok/max(1,inside_n):.2f})")


def main():
    truth = json.loads(Path(TRUTH).read_text())
    segs = truth["segments"]
    pc, emb, spans = load(SPIKE / "real-pieces/intervista-fagioli-2009.w10.p3.pieces.json")
    dur = [e - s for s, e in spans]
    labels = cluster_labels(emb, dur)
    dropped = int((labels == -1).sum())
    print(f"pieces {len(labels)}, dropped by gate {dropped} "
          f"({sum(dur[i] for i in range(len(dur)) if labels[i] == -1):.0f}s)")

    def report(tag, lab):
        cents = norm_centroids(emb, lab)
        n_ids = len(cents)

        def voice_of(i):
            k = lab[i]
            return None if k not in cents else VOICE[k]

        # majority voice per cluster, duration-weighted against the truth
        from collections import Counter, defaultdict
        votes = defaultdict(Counter)
        for i, (ps, pe) in enumerate(spans):
            k = lab[i]
            if k not in cents:
                continue
            for seg in segs:
                o = min(pe, seg["end"] / 1000.0) - max(ps, seg["start"] / 1000.0)
                if o > 0:
                    votes[k][seg["speaker"]] += o
        VOICE.clear()
        VOICE.update({k: v.most_common(1)[0][0] for k, v in votes.items()})
        report.tag = tag
        print(f"  {tag}: ids {n_ids}")
        score(segs, spans, voice_of, tag)
        straddle_check(segs, spans, voice_of)
        return lab

    VOICE = {}
    print("== shipped (no stage-2, no reassign) ==")
    report("shipped", labels)

    print(f"== stage-2 D={D} (merge only) ==")
    lab2 = stage2(emb, labels.copy(), dur, D)
    report("stage2-merge", lab2)

    print(f"== stage-2 D={D} + UNKNOWN re-assignment (full coverage) ==")
    lab3 = lab2.copy()
    cents = norm_centroids(emb, lab3)
    reassigned = 0
    for i in range(len(lab3)):
        if lab3[i] == -1 and cents:
            best, bd = None, -2.0
            for k, c in cents.items():
                d = float(np.dot(emb[i], c))
                if d > bd:
                    best, bd = k, d
            lab3[i] = best
            reassigned += 1
    print(f"  re-assigned {reassigned} dropped pieces to merged centroids")
    report("stage2+reassign", lab3)

    # sensitivity: reassignment gate variants (cap the max cosine)
    for cap in (0.30, 0.40, None):
        lab4 = lab2.copy()
        cents = norm_centroids(emb, lab4)
        n = 0
        for i in range(len(lab4)):
            if lab4[i] != -1:
                continue
            best, bd = None, -2.0
            for k, c in cents.items():
                d = float(np.dot(emb[i], c))
                if d > bd:
                    best, bd = k, d
            if cap is None or bd >= cap:
                lab4[i] = best
                n += 1
        print(f"  gate cap {cap}: re-assigned {n}")
        report(f"stage2+reassign(cap={cap})", lab4)

    # regression on the other two files (counts only, no truth exists)
    import sherpa_onnx
    for name in ("processo-de-lorenzo-1997", "panel-chiesa-pedofilia"):
        pc2, emb2, spans2 = load(SPIKE / "real-pieces" / f"{name}.w10.p3.pieces.json")
        dur2 = [e - s for s, e in spans2]
        lab = cluster_labels(emb2, dur2)
        lab2 = stage2(emb2, lab.copy(), dur2, D)
        ids0 = len(set(lab.tolist()) - {-1})
        ids2 = len(set(lab2.tolist()) - {-1})
        print(f"  {name}: shipped ids {ids0} -> stage2 ids {ids2}")


if __name__ == "__main__":
    main()
