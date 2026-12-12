# Naming threshold probe: measured summary (TASK-1070)

The tracked calibration record for `SpeakerNamer.MATCH_THRESHOLD` and `SpeakerNamer.MATCH_MARGIN`. The measuring script is `eval/naming_threshold_probe.py`; the full per-pair numbers live in `eval/diarization-spike/naming-threshold-probe.json` (gitignored local asset; the script regenerates it).

## Setup

Model: `speaker-embedding-titanet-small.onnx`, sha256 `ad4a1802485d8b34c722d2e9d04249662f2ece5d28a7a039063ca22f515a789e` (byte-identical to the app's `DiarizationModels` pin; desktop sherpa-onnx 2.0.2, the pinned AAR's version). Audio: the 1-hour 2-speaker Italian radio interview (fagioli 2009) with per-span truth; cluster side built from the cached 3 s piece embeddings (10-minute windows, the app's exact shape) grouped by true speaker, centroid = normalized sum of normalized pieces (`PieceClustering.kt:1025-1034`). Enrollment side: one whole-buffer embedding per clip through the same extractor; 64 accepted 8 s snippets on the enrollment side (8 host / 56 guest; top-purity canonical picks), 24 s concatenation control, 11 solo clips of unenrolled speakers as negatives. Deterministic: two runs byte-identical. Desktop/device extractor equivalence was measured at cosine 1.0 on identical PCM (TASK-1084); the pieces here derive from ffmpeg mp3 decode, so these are distribution-shape numbers.

## Distributions (cosine, centroid queries)

| bucket | n | min | median | p95 | max | vs 0.60 |
|---|---|---|---|---|---|---|
| same-speaker, all enrollment clips | 64 | 0.517 | 0.750 | 0.859 | 0.892 | 2 below |
| same-speaker, canonical picks | 2 | 0.736 / 0.867 | | | | 0 below |
| other enrolled speaker, same recording | 64 | 0.373 | 0.621 | 0.863 | 0.880 | 35 above |
| unenrolled speakers (best per centroid) | 2 | 0.295 / 0.382 | | | | 0 above |
| single 3 s piece, same-speaker (control) | 80 | 0.142 | 0.521 | 0.772 | 0.797 | 53 below |
| 24 s enrollment, same-speaker | 2 | 0.824 / 0.899 | | | | 0 below |
| 24 s enrollment, other-speaker | 2 | 0.765 / 0.805 | | | | 2 above |
| the two centroids to each other | 1 | 0.874 | | | | |

## What the numbers decided

- **No absolute threshold separates close same-recording voices**: the same-speaker and other-speaker ranges overlap completely (0.52-0.89 vs 0.37-0.88); the two voices' centroids sit at cosine 0.874 to each other. The pre-TASK-1070 rule (accept at >= 0.60, take the best) could name the wrong person whenever the enrolled clips were unlucky.
- **0.60 is a sound stranger gate for centroid queries**: unenrolled voices top out at 0.382 while same-speaker queries start at 0.517. Headroom on both sides.
- **The true accept/reject signal between enrolled people is the best-vs-runner-up margin**: canonical true margins measured +0.3395 and +0.0920 (24 s enrollment: +0.0935 and +0.0582); worst measured inversions (a cross print outscoring the true print) +0.0131 and +0.0860. `MATCH_MARGIN = 0.09f` covers every measured inversion; true pairs with thinner margins name nothing, per the house rule that a wrong name is worse than no name.
- **The concatenation alternative is refuted**: enrolling (and by symmetry querying) with 24 s buffers raises both sides (own 0.82-0.90, cross 0.77-0.81) without opening a gap, so switching the windowed arm to nameClusters' 30 s-concatenation query would not fix close-voice naming.

## Limits

One recording, two voices; the margin constant's edge (true margins down to 0.058, inversions up to 0.086) is single-recording evidence. Recalibrate from a second labeled recording before trusting values near the edge. The host-side enrollment pool is 8 clips versus 56 for the guest. The nameClusters query statistic (a 30 s-concatenation embedding) was not measured: the margin rule applies to both arms, and on the whole-file arm it can only reject, never rename, so any naming it suppresses there is the safe direction; measuring that cell is the open follow-up.
