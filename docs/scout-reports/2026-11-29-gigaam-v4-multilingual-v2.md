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

- GigaAM-Multilingual-v2 quantizations (9): is one an ONNX/sherpa export? If yes, the eval bench can run next session.
- k2-fsa/sherpa-onnx: any issue/PR for GigaAM streaming or Multilingual-v2 support (the is_giga_am flag's version requirements vs our .sherpa-version pin also needs a check before the catalog work).

## Addendum (maintainer, same evening)

- Multilingual-v2 ONNX quantization exists already: ai-babai/gigaam-multilingual-v2-onnx ("only onnx quant so far": not yet in a sherpa layout, so the eval bench waits for the transducer packaging or our own export with the v4 scripts).

- Maintainer live check #2: English spoken by a PERSIAN speaker, v3 vs v4: v4 (the regular bilingual, not the multilingual) understands accented English where v3 does not. Accented/L2 English is our known pain axis (the Parakeet auto-LID latches English on accented audio, GH #146 class), so the bilingual head is a quality gain beyond the RU WER table.
