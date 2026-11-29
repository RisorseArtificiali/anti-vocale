# Scout: GigaAM-v4 + GigaAM-Multilingual-v2 (Sber / ai-sage)

2026-11-29, focused run (maintainer tip "SberAM v4 + Multilingual is out, it's a streaming model that transcribes as you talk"). Sources: the two ai-sage model cards, the community sherpa conversions (Altushkins/GigaAM-v4-onnx, CaptainBlt/diktum-gigaam-v4-sherpa), the GigaAM collection page. All claims below carry their source; nothing is from memory alone.

## The release (two models, both MIT, both updated 3 days ago)

- ai-sage/GigaAM-v4: 238M params, RU+EN, dual-head (raw + e2e with native casing/punctuation/digits/ё), full-context AND streaming (160/320/640ms), ONNX export built into the official package (full + streaming graphs).
- ai-sage/GigaAM-Multilingual-v2: 776M params, 21 languages, same dual-head and streaming design, language conditioning (explicit tag or auto), 10M hours pretrain / 155k supervised.

## GigaAM-v4 card

RU WER avg 5.99% vs GigaAM-v3 9.51% (the model we ship for Russian): a ~37% relative upgrade on our existing slot, plus RU+EN code-switching (clean script handling on IT terms) and native punctuation. EN Open ASR avg 7.28 (Qwen3 6.67 better, Parakeet TDT-CTC 7.85, Whisper large-v3 7.70).

sherpa-onnx path: PROVEN, twice, independently, in the days after release:
- Altushkins/GigaAM-v4-onnx: int8 nemo_transducer, 247.5MB, feature_dim 64, bpe.vocab for hotwords (modified_beam_search, score ~1.5; at 3.0 it invents hotwords), plus RU-only and RU+EN CTC variants (240MB).
- CaptainBlt/diktum-gigaam-v4-sherpa: int8 e2e RNN-T packaged for a dictation app; measured WER 3.17% on 180 RU utterances = parity with official fp32 (144/180 transcripts identical); ~60x realtime CPU.

Scores: quality 4 (RU big, EN fine) | size 5 (247MB int8) | feasibility 5 (two proven conversions) | coverage 3 (RU+EN both already served) | importability 4 | maintenance 4 => composite 8.6/10.

Import path: the direct one is a BUILT-IN catalog upgrade of the GigaAM RU slot (app release; featureDim 64 already handled by our GigaAM v3 path). A community-catalog Transducer entry could reach users TODAY with no release, but the external Transducer family's featureDim is 80 by default: the 64-bin GigaAM exception must be verified in ModelFamilySupport before an entry (the v3 built-in does not prove the external family accepts it).

## GigaAM-Multilingual-v2 card

Their WER table (full-context, auto mode; their bench, NOT ours):
- Italian 2.28% = best in table (Parakeet Ultra 2.65, Qwen3 3.54, Whisper large-v3 3.68). German 3.16, Spanish 3.06, French 5.36, Dutch 2.72, Polish 3.40, Portuguese 4.32, Russian 2.30, Romanian 4.90. English 5.42 (Qwen3 4.55 better).
- Eleven languages where every competitor is useless (WER 70-130%): Azerbaijani, Bashkir, Belarusian, Armenian, Georgian, Kyrgyz, Kazakh, Tajik, Turkmen, Tatar, Uzbek. GigaAM-M serves them at 2.5-6.9%.
- NOT covered from our tradition set: tr, uk, hi, fa, he, el, vi, ko, zh, ar, fi.

Honest caveat on the Italian number: their bench and ours differ (their Parakeet Ultra 2.65 vs our measured 5.4 on fagioli-class audio). The transferable claim is the RELATIVE edge (~14% better than Parakeet Ultra on their IT set), not the absolute. A run in eval/ decides.

sherpa-onnx path: NOT YET CONVERTED by anyone (both community conversions are v4). Same Zapformer/nemo_transducer family so the export should ride the same path, but the language conditioning (tag or auto) is a model input whose survival through the ONNX + sherpa layout is UNVERIFIED; the paired SentencePiece tokenizers are per head, not per language. Integration risk medium-high until a conversion exists. The model tree already lists 9 quantizations: worth checking whether one is an ONNX export.

Scores: quality 5 (IT best-in-table + an 11-language monopoly) | size 3 (int8 likely ~700-800MB, inside our 1GB ceiling) | feasibility 3 (no sherpa conversion yet) | coverage 5 | importability 3 | maintenance 4 => composite 7.8/10.

## Streaming (the maintainer's point)

Both models stream natively at 160ms with the FORMATTED e2e text arriving incrementally; that is genuinely "transcribes as you talk". But every sherpa-onnx conversion so far is OFFLINE (OfflineRecognizer). Our streaming slot (Nemotron, OnlineRecognizer) is untouched by this release until either sherpa adds a GigaAM streaming path or a community streaming conversion appears. Watch k2-fsa for it; do not assume.

## Recommendations

1. Catalog GigaAM-v4 int8 as the Russian upgrade (built-in slot swap; pick the Diktum or Altushkins package, both MIT-derivative, pin sha256 locally per the TASK-661 rule). Expected: RU WER 9.5 -> ~6.0, native punctuation already true for v3 stays true, plus RU+EN code-switching. If the external-family featureDim check passes, ALSO a community-catalog entry today without a release.
2. Bench Multilingual-v2 in eval/ the moment a sherpa conversion exists (or we make one with the v4 export scripts adapted). Italian on OUR bench is the deciding number; if it beats Parakeet on fagioli-class audio, it is a built-in catalog candidate at ~800MB.
3. Keep the CIS coverage in the pocket: 11 languages with no working alternative anywhere in our catalog; even at "unverified quality" they are pure gain for users we currently cannot serve. This belongs in the next languages sweep.
4. Hotwords synergy: both conversions ship bpe.vocab for sherpa contextual biasing; our keyword biasing (TASK-858 family) rides the same mechanism. The Diktum warning (score 1.5, above 3.0 invents hotwords) matches our own score-ladder findings.

## Watch list additions

- RESOLVED (same evening, see second addendum): a sherpa-onnx conversion of Multilingual-v2 exists and works in-app on our sherpa 2.0.2 pin.
- k2-fsa/sherpa-onnx: any issue/PR for GigaAM streaming support. Notable: the Zapformer encoder itself comes FROM k2-fsa (icefall PR #2082, per the Habr article), so first-party sherpa support for the streaming mode is plausible; watch for it.

## Addendum (maintainer, same evening)

- Multilingual-v2 ONNX quantization exists already: ai-babai/gigaam-multilingual-v2-onnx ("only onnx quant so far": not yet in a sherpa layout, so the eval bench waits for the transducer packaging or our own export with the v4 scripts).

- Maintainer live check #2: English spoken by a PERSIAN speaker, v3 vs v4: v4 (the regular bilingual, not the multilingual) understands accented English where v3 does not. Accented/L2 English is our known pain axis (the Parakeet auto-LID latches English on accented audio, GH #146 class), so the bilingual head is a quality gain beyond the RU WER table.

## Second addendum (same evening: the Habr article, a working Multilingual-v2 conversion, an in-app trial)

### The official article

Sber's engineering post (Habr, 2026-11-27, bolotovdm): https://habr.com/ru/companies/sberbank/articles/1112846/ . Facts beyond the model cards:

- Zapformer is FROM k2-fsa: the encoder architecture is icefall PR #2082. First-party sherpa-onnx support for GigaAM streaming later is therefore plausible, not speculative.
- Optimizer switched AdamW -> ScaledMuon (also from icefall); pretrain 10M+ hours VAD-filtered unlabeled audio, teachers = GigaChat3.5 Omni + OmniASR LLM 1B audio encoders (2000 clusters each), streaming-mode distillation DURING pretraining (full-context and chunked modes alternated per batch).
- Language conditioning in Multilingual-v2: FiLM at encoder blocks 4/8/12/16/20/24 plus late fusion before both heads. Hints: one language (ru), several (ru-en), or auto.
- Their own GigaAM VAD (1.33M params, 5 Conformer blocks) replaces pyannote for long-recording segmentation: speech prob every 40ms over 10s windows, pauses up to 700ms merged, 200ms edge padding, ASR segments capped at 30s.
- Their benchmark table (their bench, macro): RU avg GigaAM-v4 5.99, GigaAM-Multilingual-v2 5.57 (the MULTILINGUAL beats the RU specialist on RU), Nemotron 30B-A4B 14.48, Parakeet Ultra 627M 12.84, Whisper large-v3 16.01. EN avg: v4 7.28, M-v2 7.35, Nemotron 5.55, Parakeet Ultra 6.03, Whisper 7.70. Radar claim: lowest WER of the compared open-weight set (Whisper large-v3, Qwen3-ASR 1.7B, Omnilingual LLM 7B, Nemotron 30B-A4B, Kimbie-2-Fast, Parakeet Ultra) on 18 of 21 languages.
- Multilingual-v2 supervised data: 62.6M recordings, 155.9k hours, 21 languages. BPE vocab: raw 2026 tokens, e2e 4026 (+blank).

### mercxry/sherpa-onnx-gigaam-multilingual-v2-e2e-int8 (verified via HF API + card)

The "no sherpa conversion yet" blocker is GONE. Independent conversion of the rnnt revision:

- Files (HF tree API, exact): encoder.int8.onnx 777,709,751 B (741.6 MB, dynamic QUInt8), decoder.onnx 8.4 MB (fp32), joiner.onnx 6.6 MB (fp32), tokens.txt 40 KB, export-onnx.py included. Total ~757 MB.
- e2e head (formatted output: casing, punctuation, digits). Raw head in the sibling repo sherpa-onnx-gigaam-multilingual-v2-raw-int8 (same encoder weights).
- Language conditioning is FIXED to auto inside the encoder graph: no language pin is possible in this conversion.
- Upstream full-context limit 30s; longer audio must be VAD-split (our external Transducer path already does exactly that).
- encoder metadata is_giga_am=1 -> 64-bin log-mel, no normalisation. Card says tested with sherpa-onnx 2.0.3 and outputs match PyTorch on ru/en/de/es/fr/it clips.
- License MIT (from ai-sage). Zero downloads tracked so far (brand new).

### Maintainer live trial #3: imported and run IN ANTI-VALE

External Transducer import of the mercxry package on the RMX3853, long Russian conversational voice memo. Result: WORKS on our shipped sherpa-onnx 2.0.2 AAR (device proof beats the card's 2.0.3 note; no sherpa bump needed for the import path). Output quality on conversational Russian is strong: native casing, punctuation and digits from the e2e head visible in the transcript. Two expected rough edges, both inherent to this conversion, not app bugs:

- Text arrives split by chunks: the 30s full-context cap plus our VAD segmentation means each chunk is its own cue; there is no cross-chunk context in this offline conversion (the official streaming mode is not in it).
- Slower processing: 776M params, only the encoder is int8 (decoder and joiner stay fp32).

### Consequence for the recommendations

Recommendation 2 (bench Multilingual-v2 on OUR eval) is unblocked NOW: download the mercxry package, run the fagioli-class Italian bench (run_baseline.py needs a new backend preset or an ad-hoc scorer following the smoke_nemotron.py pattern; eval venv sherpa 2.0.2 matches the pin). The deciding number is Italian on our bench vs Parakeet. The CIS-coverage pocket (recommendation 3) also becomes catalogable today via the same entry mechanism as the v4 catalog work in TASK-1082: same family (Transducer), same featureDim-64 exception to verify in ModelFamilySupport.

## Third addendum: the Italian bench verdict (same night)

Ran the same evening on the Mac (sherpa 2.0.2 venv = the pin; both heads; 11-clip fagioli set; greedy, 4 threads, tail pad 1.0s, 30s chunk cap never hit since all clips are short):

| Backend | mean WER | mean CER | loops |
|---|---|---|---|
| parakeet (TDT v3 int8, run 2026-10-29, same clips) | 0.041 | 0.016 | 0 |
| gigaam_m2_raw (raw head int8) | 0.079 | 0.047 | 0 |
| gigaam_m2 (e2e head int8) | 0.099 | 0.071 | 0 |

Verdict: GigaAM-Multilingual-v2 does NOT beat Parakeet on our Italian bench; it is ~2x the errors (7.9-9.9% vs 4.1%). Their "Italian 2.28% best-in-table" does not transfer to conversational voice-memo audio, exactly the transferability caveat above (their Parakeet-Ultra 2.65 vs our Parakeet 4.1 on the same role shows the bench gap). NOT a built-in candidate for Italian. The model's remaining value for us is unchanged: the 11-language CIS monopoly, and Russian where the v4 entry (247MB) serves better than this 757MB package.

Number-formatting artifact, both directions: our informal refs mix digits and spelled numbers; the e2e head writes digits, the raw head spells out, and normalize_it does neither expansion. cosentino's refs use digits, so the RAW head pays there ("quattro" vs "4") while michele/fabio2 refs spell out and the E2E head pays. The 2pp e2e-vs-raw gap is partly this ref-style noise; the robust claim is the ~2x gap to Parakeet either way.

Speed (one run, desktop observation, NOT on-device): 169s of audio decoded in ~7s per head on the Mac (12-core, 4 threads) = ~24x realtime; the on-device datum remains the maintainer's phone observation (slower than Parakeet on the RMX3853).

Harness facts learned (run_baseline.py, committed):

- sherpa 2.0.2 OfflineStream accepts exactly ONE accept_waveform; a second accept raises "AcceptWaveform called after InputFinished()". The offline tail pad is now concatenated into the window (same audio content). Multi-window decode with fresh streams works.
- The two head repos are NOT file-interchangeable despite identical encoder weights: vocab_size lives in the ENCODER graph metadata (4026 e2e vs 2026 raw) and sherpa's InitJoiner checks it against the joiner output dim; a symlinked cross-head mix fails at load.
- feature_dim is now per-preset (GigaAM 64; everything else stays 80).
