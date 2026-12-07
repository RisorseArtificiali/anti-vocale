"""TASK-1085 boundary pass bench: does split-at-boundary + winner-take-all
half assignment fix the straddle flip class, measured on the real spike files
with the same cue-duration-weighted metric stage2_full_coverage.py used.

THE GATE (TASK-1085 #10): the app implementation starts ONLY if the straddle
number moves (0.57 today, toward the 0.77 inside-piece rate), the overall
cue-weighted agreement does not fall below 0.767 beyond the ~0.003 noise
band, and the id-count regression holds (processo 6->2, panel 6->5). A
refuted lever is a valid outcome and gets recorded as one.

TRUTH PROVENANCE (the /tmp/truth2 blocker, resolved 2026-12-07): the original
/tmp/truth2/intervista-fagioli-2009.json was rebuilt BYTE-EXACT and archived
at eval/diarization-spike/truth/intervista-fagioli-2009.json. Recovery chain,
every step read from the surviving session transcripts: the truth was built
on 2026-11-29 from the TASK-1067 replay run's app cues
(sqlite3 "select segments from logs where taskId='spi-tr-1795939371281-8864aeee'",
1103 cues, the staged file carried 120s of leading silence) with per-cue roles
assigned by reading the cue texts (the content triangulation: 2 voices, host +
one psychoanalyst guest; role index ranges recovered verbatim from
/tmp/assign_roles.py in the transcript), each cue shifted by -120s to
real-audio time. Validation of the recovered copy: 1103 segments, max end
3600266 ms, host 279 / guest 824 cue split, total talk 3058.97s; the max_end
value matches the independently recorded 2026-12-01 probe output
("n_segs 1103 max_end 3600266") and the 824 guest count matches the
assign_roles range table computed independently. The known mild circularity
(truth roles derived from OUR cue texts) stands, as Fable flagged in
TASK-1085 #6: it applies to the 0.57/0.77 baseline equally, so the A/B delta
of this probe is not inflated by it.

ORACLE CAVEAT (verbatim, keep in every future rerun): the prototype gets the
truth boundary, the app will only have estimated cue edges; the gate proves
the MECHANISM, split-embed halves decide sides better than the mixed
embedding.

METHOD: run the shipped chain exactly as stage2_full_coverage.py's adopted
row (FastClustering at 0.8 + gated absorption floor/gate, stage-2 merge at
D=0.25, full nearest-centroid reassignment of absorbed-dropped pieces), then
the boundary prototype: every straddling piece that passes the app guards
(sits at a genuine label transition A->B, its own label one of A/B, not the
last piece) is split at the truth boundary; both halves are re-embedded from
the real audio, each half clipped to HALF_CLIP_S nearest the boundary (the
brief's UNMEASURED constant; a 10s variant is printed alongside), and each
half goes WHOLLY to the nearer of the two contender centroids (exclusive
two-contender argmax). Contender labels come from the pre-split label array
snapshot, matching the app's single-pass behavior. The cluster->voice map is
computed ONCE on the shipped-chain labeling and held fixed for before/after,
so the metric definition cannot drift.

Usage: eval/.venv/bin/python eval/boundary_pass_probe.py
"""
import json
import sys
import time
from collections import Counter, defaultdict
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).parent))
from second_stage_merge_probe import SPIKE, stage2  # noqa: E402
from diarization_windowed import absorb_small  # noqa: E402
from audio_loader import load_audio  # noqa: E402

AUTO_THRESHOLD = 0.8
FLOOR, FRACTION, MIN_S, MAXD = 30.0, 0.02, 10.0, 0.45
D = 0.25
TRUTH = SPIKE / "truth/intervista-fagioli-2009.json"
RATE = 16_000
HALF_CLIP_S = 8.0   # the brief's UNMEASURED constant; 10.0 printed alongside
MIN_HALF_S = 0.2    # below this the extractor is not ready; keep the old label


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


def shipped_chain(emb, dur):
    """The adopted stage2_full_coverage row: cluster + gated absorb, stage-2
    merge at D, full nearest-centroid reassignment of dropped pieces."""
    labels = cluster_labels(emb, dur)
    lab = stage2(emb, labels.copy(), dur, D)
    cents = norm_centroids(emb, lab)
    reassigned = 0
    for i in range(len(lab)):
        if lab[i] == -1 and cents:
            best, bd = None, -2.0
            for k, c in cents.items():
                d = float(np.dot(emb[i], c))
                if d > bd:
                    best, bd = k, d
            lab[i] = best
            reassigned += 1
    return lab, reassigned


def truth_boundaries(segs):
    """Truth voice-change times (s) with the voices on each side."""
    return [(b["start"] / 1000.0, a["speaker"], b["speaker"])
            for a, b in zip(segs, segs[1:]) if a["speaker"] != b["speaker"]]


def truth_votes(segs, lo, hi):
    votes = {}
    for seg in segs:
        o = min(hi, seg["end"] / 1000.0) - max(lo, seg["start"] / 1000.0)
        if o > 0:
            votes[seg["speaker"]] = votes.get(seg["speaker"], 0.0) + o
    return votes


def dominant(segs, lo, hi):
    votes = truth_votes(segs, lo, hi)
    return max(votes, key=votes.get) if votes else None


def score(truth_segs, spans, voice_of_piece, name):
    """Cue-duration-weighted agreement over ALL truth time (the c1 metric);
    identical to stage2_full_coverage.score, kept verbatim so the numbers are
    comparable."""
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


def straddle_data(truth_segs, spans, voice_of_piece):
    """The flip metric of stage2_full_coverage.straddle_check, returning the
    counts so before/after can be printed in the same format."""
    boundaries = [t for t, _, _ in truth_boundaries(truth_segs)]
    strad_ok = strad_n = inside_ok = inside_n = 0
    for i, (ps, pe) in enumerate(spans):
        v = voice_of_piece(i)
        if v is None:
            continue
        hits = [b for b in boundaries if ps < b < pe]
        votes = truth_votes(truth_segs, ps, pe)
        if not votes:
            continue
        dom = dominant(truth_segs, ps, pe)
        if len(hits) and len(votes) > 1:
            strad_n += 1
            strad_ok += v == dom
        else:
            inside_n += 1
            inside_ok += v == dom
    return strad_ok, strad_n, inside_ok, inside_n


def print_straddle(strad_ok, strad_n, inside_ok, inside_n):
    print(f"  straddling pieces: {strad_ok}/{strad_n} agree "
          f"({strad_ok/max(1,strad_n):.2f}) vs inside {inside_ok}/{inside_n} "
          f"({inside_ok/max(1,inside_n):.2f})")


def voice_map(lab, spans, segs, cents):
    """Majority truth voice per cluster, duration-weighted; computed once on
    the shipped-chain labeling and held fixed across before/after."""
    votes = defaultdict(Counter)
    for i, (ps, pe) in enumerate(spans):
        k = lab[i]
        if k not in cents:
            continue
        for seg in segs:
            o = min(pe, seg["end"] / 1000.0) - max(ps, seg["start"] / 1000.0)
            if o > 0:
                votes[k][seg["speaker"]] += o
    return {k: v.most_common(1)[0][0] for k, v in votes.items()}


def embed(extractor, samples, lo, hi):
    stream = extractor.create_stream()
    stream.accept_waveform(RATE, samples[int(lo * RATE):int(hi * RATE)])
    stream.input_finished()
    if not extractor.is_ready(stream):
        return None
    v = np.asarray(extractor.compute(stream), dtype=np.float32)
    n = np.linalg.norm(v)
    return v / n if n > 0 else v


def boundary_pass(name, segs, spans, lab, cents, voice, extractor, samples, clip_s):
    """Split A/B-labeled straddling pieces at the truth boundary; each half is
    re-embedded (clipped to clip_s nearest the boundary) and assigned wholly
    to the nearer contender centroid. Returns (spans2, lab2, stats)."""
    t0 = time.monotonic()
    bounds = truth_boundaries(segs)
    n = len(spans)
    g_last = g_ab = g_island = g_self = 0
    handle = {}  # piece idx -> (boundary time, contender A, contender B)
    for i, (ps, pe) in enumerate(spans):
        hits = [(t, va, vb) for t, va, vb in bounds if ps < t < pe]
        votes = truth_votes(segs, ps, pe)
        if not hits or len(votes) < 2:
            continue  # not a straddler (or single-voice piece)
        prev, nxt = (lab[i - 1], lab[i + 1]) if 0 < i < n - 1 else (None, None)
        if nxt is None:
            g_last += 1
            continue  # last-piece guard (covers the first piece too)
        if prev == nxt or prev not in cents or nxt not in cents:
            g_ab += 1
            g_island += int(lab[i] != prev)  # island: third label between equal runs
            continue  # not a genuine A->B transition
        if lab[i] not in (prev, nxt):
            g_self += 1
            continue  # piece is not one of the two contenders (A/B guard)
        handle[i] = (hits[0][0], prev, nxt)  # first truth boundary wins

    def nearer(v, a, b):
        return a if float(np.dot(v, cents[a])) >= float(np.dot(v, cents[b])) else b

    spans2, lab2 = [], []
    split_n = embedfail_n = 0
    mech = []  # (before_ok, left_ok, right_ok) per split piece
    for i, (ps, pe) in enumerate(spans):
        if i not in handle:
            spans2.append((ps, pe))
            lab2.append(lab[i])
            continue
        bt, prev, nxt = handle[i]
        vl = embed(extractor, samples, max(ps, bt - clip_s), bt)
        vr = embed(extractor, samples, bt, min(pe, bt + clip_s))
        if (vl is None or vr is None
                or bt - max(ps, bt - clip_s) < MIN_HALF_S
                or min(pe, bt + clip_s) - bt < MIN_HALF_S):
            embedfail_n += 1
            spans2.append((ps, pe))
            lab2.append(lab[i])
            continue
        la, lb = nearer(vl, prev, nxt), nearer(vr, prev, nxt)
        spans2.append((ps, bt))
        lab2.append(la)
        spans2.append((bt, pe))
        lab2.append(lb)
        split_n += 1
        dom_piece = dominant(segs, ps, pe)
        dom_l = dominant(segs, ps, bt)
        dom_r = dominant(segs, bt, pe)
        mech.append((voice[lab[i]] == dom_piece, voice[la] == dom_l,
                     voice[lb] == dom_r))
    wall = time.monotonic() - t0
    print(f"  straddlers seen {len(handle) + g_last + g_ab + g_self}; guards: "
          f"last-piece {g_last}, not-A/B-transition {g_ab} (of which islands "
          f"{g_island}, the rest inside same-label runs), not-self-labeled "
          f"{g_self}; split {split_n} (embed-fail kept {embedfail_n}); "
          f"boundary-stage wall {wall:.1f}s at clip {clip_s:g}s")
    ok_before = sum(1 for b, _, _ in mech if b)
    l_ok = sum(1 for _, l, _ in mech if l)
    r_ok = sum(1 for _, _, r in mech if r)
    half_n = 2 * split_n
    print(f"  mechanism on the split set: whole-piece correct {ok_before}/"
          f"{len(mech)} ({ok_before/max(1,len(mech)):.2f}) -> halves correct "
          f"{l_ok + r_ok}/{half_n} ({(l_ok + r_ok)/max(1,half_n):.2f}) "
          f"[left {l_ok}/{split_n}, right {r_ok}/{split_n}]")
    return spans2, lab2, {"wall": wall, "split": split_n, "handled": len(mech),
                          "before_ok": ok_before, "half_ok": l_ok + r_ok,
                          "half_n": half_n}


def run_truth_file(name):
    truth = json.loads(Path(TRUTH).read_text())
    segs = truth["segments"]
    pc, emb, spans = load(SPIKE / "real-pieces" / f"{name}.w10.p3.pieces.json")
    dur = [e - s for s, e in spans]
    lab, reassigned = shipped_chain(emb, dur)
    cents = norm_centroids(emb, lab)
    voice = voice_map(lab, spans, segs, cents)
    print(f"== {name}: pieces {len(lab)}, re-assigned {reassigned}, "
          f"shipped-chain ids {len(cents)}")

    def voice_of(arr):
        return lambda i: voice.get(arr[i])

    print("  -- BEFORE (shipped chain; the TASK-1085 #9 adopted row recorded "
          "agr 0.767 / 2155s of 2811s, straddle 37/65 = 0.57 vs inside "
          "772/1017 = 0.76; the 36/63 vs 773/1000 figures in the comment "
          "belong to the shipped row) --")
    ok0, tot0 = score(segs, spans, voice_of(lab), "before overall")
    s0 = straddle_data(segs, spans, voice_of(lab))
    print_straddle(*s0)

    import sherpa_onnx
    extractor = sherpa_onnx.SpeakerEmbeddingExtractor(
        sherpa_onnx.SpeakerEmbeddingExtractorConfig(
            model=str(SPIKE / "models/titanet-small.onnx"), num_threads=4))
    samples = load_audio(SPIKE / "audio" / f"{name}.mp3", RATE)

    results = {}
    for clip_s in (HALF_CLIP_S, 10.0):
        print(f"  -- AFTER boundary pass, half clip {clip_s:g}s --")
        spans2, lab2, st = boundary_pass(name, segs, spans, lab, cents, voice,
                                         extractor, samples, clip_s)
        assert set(lab2) == set(lab.tolist()), "boundary pass must not add ids"
        ok1, tot1 = score(segs, spans2, voice_of(lab2), f"after overall (clip {clip_s:g}s)")
        s1 = straddle_data(segs, spans2, voice_of(lab2))
        print_straddle(*s1)
        print(f"  overall delta {(ok1/max(1,tot1)) - (ok0/max(1,tot0)):+.4f} agr, "
              f"{ok1 - ok0:+.0f}s correct; ids before/after {len(cents)}/"
              f"{len(set(lab2))} (unchanged by construction; asserted); "
              f"boundary-stage wall {st['wall']:.1f}s")
        results[clip_s] = (ok1, tot1, s1, st)
    return ok0, tot0, s0, results


def run_no_truth(name):
    """Regression: shipped-chain id counts only (no truth exists for these
    files; the original bench did the same). Without truth boundaries the
    boundary pass has nothing to split, so ids cannot move."""
    pc, emb, spans = load(SPIKE / "real-pieces" / f"{name}.w10.p3.pieces.json")
    dur = [e - s for s, e in spans]
    lab0, _ = shipped_chain(emb, dur)
    ids0 = len(set(lab0.tolist()))
    print(f"== {name}: shipped-chain ids {ids0} (no truth file: score/straddle "
          f"undefined; boundary pass is a no-op, ids before/after {ids0}/{ids0})")
    return ids0


def main():
    print("ORACLE CAVEAT: the prototype gets the truth boundary, the app will "
          "only have estimated cue edges; the gate proves the MECHANISM, "
          "split-embed halves decide sides better than the mixed embedding.")
    run_truth_file("intervista-fagioli-2009")
    run_no_truth("processo-de-lorenzo-1997")
    run_no_truth("panel-chiesa-pedofilia")


if __name__ == "__main__":
    main()
