#!/usr/bin/env bash
# TASK-1093 four-leg bench runner. One model in RAM at a time; per leg:
# fagioli 11-clip set (run_baseline), noisy synthetic set (bench_noisy_1093),
# FLEURS 32-config x 40-clip slice (fleurs_bench, jiwer normalization;
# numbers comparable within that script only).
#
# Language slices (maintainer directive 2026-12-01): 9 chronic-gap+it, 10 core
# tradition, 13 extra EU (fluid's 25-lang claim; rumble runs them too so the
# table stays rectangular - its tags do not cover them, which the run itself
# will show). ko/zh additionally report space-stripped CER.
set -uo pipefail
cd "$(dirname "$0")/.."   # eval/
PY=./.venv/bin/python
LOG=scripts_1093
mkdir -p "$LOG"
STAMP=20261201

LANGS="it_it,el_gr,vi_vn,ko_kr,cmn_hans_cn,fi_fi,fa_ir,ar_eg,he_il,de_de,es_419,fr_fr,ru_ru,pt_br,nl_nl,pl_pl,tr_tr,uk_ua,en_us,bg_bg,hr_hr,cs_cz,da_dk,et_ee,hu_hu,lv_lv,lt_lt,mt_mt,sk_sk,sl_si,sv_se,ro_ro"

fle() { # fle <leg> <kind> [extra args...]
  local leg="$1" kind="$2"; shift 2
  echo "=== FLEURS $leg start $(date '+%H:%M:%S')" >> "$LOG/timeline.log"
  "$PY" fleurs_bench.py --kind "$kind" --langs "$LANGS" --clips 40 \
    "$@" --out "results/fleurs40_${leg}_${STAMP}.json" \
    > "$LOG/fleurs_${leg}.log" 2>&1 || echo "FLEURS $leg FAILED" >> "$LOG/timeline.log"
  echo "=== FLEURS $leg done $(date '+%H:%M:%S')" >> "$LOG/timeline.log"
}

leg() { # leg <backend-key> <fleurs-kind> [extra fleurs args...]
  local b="$1"; shift
  echo "=== LEG $b start $(date '+%H:%M:%S')" >> "$LOG/timeline.log"
  "$PY" run_baseline.py --backends "$b" > "$LOG/fagioli_${b}.log" 2>&1 \
    || echo "fagioli $b FAILED" >> "$LOG/timeline.log"
  "$PY" bench_noisy_1093.py --backend "$b" > "$LOG/noisy_${b}.log" 2>&1 \
    || echo "noisy $b FAILED" >> "$LOG/timeline.log"
  fle "$b" "$@"
  echo "=== LEG $b done $(date '+%H:%M:%S')" >> "$LOG/timeline.log"
}

M=models
leg parakeet transducer --model-type nemo_transducer \
  --encoder "$M/parakeet-tdt-0.6b-v3-int8/encoder.int8.onnx" \
  --decoder "$M/parakeet-tdt-0.6b-v3-int8/decoder.int8.onnx" \
  --joiner "$M/parakeet-tdt-0.6b-v3-int8/joiner.int8.onnx" \
  --tokens "$M/parakeet-tdt-0.6b-v3-int8/tokens.txt"

leg parakeet_perchannel transducer --model-type nemo_transducer \
  --encoder "$M/parakeet-v3-perchannel-int8/encoder.int8.onnx" \
  --decoder "$M/parakeet-v3-perchannel-int8/decoder.int8.onnx" \
  --joiner "$M/parakeet-v3-perchannel-int8/joiner.int8.onnx" \
  --tokens "$M/parakeet-v3-perchannel-int8/tokens.txt"

leg fluid_speech_pro transducer --model-type nemo_transducer \
  --encoder "$M/fluid-speech-pro-int8/encoder-model.int8.onnx" \
  --decoder "$M/fluid-speech-pro-int8/decoder.int8.onnx" \
  --joiner "$M/fluid-speech-pro-int8/joiner.int8.onnx" \
  --tokens "$M/fluid-speech-pro-int8/vocab.txt"

leg rumble_int8 qwen3_asr \
  --conv_frontend "$M/rumble-2-flash-int8/conv_frontend.onnx" \
  --encoder "$M/rumble-2-flash-int8/encoder.int8.onnx" \
  --decoder "$M/rumble-2-flash-int8/decoder.int8.onnx" \
  --tokenizer "$M/rumble-2-flash-int8/tokenizer"

echo "BENCH COMPLETE $(date)" >> "$LOG/timeline.log"
