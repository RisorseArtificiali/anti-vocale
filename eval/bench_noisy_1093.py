#!/usr/bin/env python3
"""TASK-1093 noisy leg: any run_baseline BACKENDS entry on the synthetic
noise set (eval/clips_noisy: agnese/carlo/carolina/cesco x pink/white x
SNR 0/5/10 dB, refs = the clean transcript of the stem before "__").

Same helpers and normalization as run_baseline (identical audio and refs
across legs; the deliverable here is the hard-audio axis the scout named
for the perchannel-vs-stock decision). Per-clip decode time is recorded so
the aggregate RTF bounds decode only, on this Mac, this set.
"""
import argparse
import sys
import time
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
import run_baseline as rb  # noqa: E402
from audio_loader import load_audio  # noqa: E402

EVAL = Path(__file__).resolve().parent


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--backend", required=True,
                    help="a BACKENDS key from run_baseline.py")
    args = ap.parse_args()

    cfg = rb.BACKENDS[args.backend]
    rec, is_online = rb.build_recognizer(cfg)
    pairs = []
    for c in sorted((EVAL / "clips_noisy").iterdir()):
        if c.suffix.lower() not in rb.AUDIO_EXTS:
            continue
        stem = c.stem.split("__")[0]
        tx = EVAL / "transcripts" / f"{stem}.txt"
        if not tx.is_file():
            print(f"  ! no transcript for {c.name}, skipped")
            continue
        pairs.append((c, tx))
    if not pairs:
        sys.exit("no noisy pairs found")

    agg_w, agg_c, audio_s, decode_s = [], [], 0.0, 0.0
    n_looped = 0
    for clip, ref in pairs:
        samples = load_audio(clip, sample_rate=rb.SAMPLE_RATE)
        dur = len(samples) / rb.SAMPLE_RATE
        ref_tokens = rb.tokenize(ref.read_text())
        t0 = time.time()
        hyp = rb.recognize_online(rec, samples, cfg) if is_online \
            else rb.recognize_offline(rec, samples, cfg)
        dt = time.time() - t0
        hyp_tokens = rb.tokenize(hyp)
        w = rb.wer(ref_tokens, hyp_tokens) * 100
        c = rb.cer(rb.normalize_it(ref.read_text()), rb.normalize_it(hyp)) * 100
        if rb.repetition_loops(hyp_tokens):
            n_looped += 1
        agg_w.append(w)
        agg_c.append(c)
        audio_s += dur
        decode_s += dt
        print(f"{clip.name:28s} {w:6.2f}% {c:6.2f}% {dt/dur:5.2f}x  {hyp[:50]}")
    print(
        f"\n{args.backend} noisy-{len(pairs)}: WER {np.mean(agg_w):.2f}%  "
        f"CER {np.mean(agg_c):.2f}%  looped {n_looped}/{len(pairs)}  "
        f"audio {audio_s:.1f}s decode {decode_s:.1f}s RTF {decode_s/audio_s:.3f}"
    )


if __name__ == "__main__":
    main()
