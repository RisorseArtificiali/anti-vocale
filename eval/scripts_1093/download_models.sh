#!/usr/bin/env bash
# TASK-1093 bench model fetch (public HF repos, read-only). Downloads into
# eval/models/<name>/ (gitignored by *.onnx; nothing here gets committed).
# Transport: the hf CLI, same as the gigaam M-v2 precedent (.cache/huggingface
# markers inside those dirs). sha256 pins: stock parakeet = the app catalog's
# pins; perchannel decoder/joiner/tokens are verified EQUAL to those pins,
# proving the repo's "unchanged except encoder" claim on our own copy.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"   # eval/
M="$ROOT/models"
DL="$ROOT/scripts_1093/downloads.log"
mkdir -p "$ROOT/scripts_1093"
: > "$DL"
FAILED=0
fetch() { # fetch <repo> <file> <destdir>
  local repo="$1" file="$2" dest="$3"
  if [[ -s "$dest/$file" ]]; then echo "SKIP $file" >> "$DL"; return 0; fi
  echo "GET $repo/$file" >> "$DL"
  if ! hf download "$repo" "$file" --local-dir "$dest" >> "$DL" 2>&1; then
    echo "FAIL $repo/$file" >> "$DL"; FAILED=1; return 1
  fi
  [[ -s "$dest/$file" ]] || { echo "FAIL $repo/$file (empty)" >> "$DL"; FAILED=1; return 1; }
}

# 1. stock parakeet v3 int8 (reference leg; catalog-pinned)
S="$M/parakeet-tdt-0.6b-v3-int8"
for f in encoder.int8.onnx decoder.int8.onnx joiner.int8.onnx tokens.txt; do
  fetch pantinor/parakeet-tdt-0.6b-v3-int8 "$f" "$S"
done

# 2. perchannel encoder swap (WhoSpoke re-quant)
P="$M/parakeet-v3-perchannel-int8"
for f in encoder.int8.onnx decoder.int8.onnx joiner.int8.onnx tokens.txt; do
  fetch Magister7/parakeet-tdt-0.6b-v3-int8-perchannel "$f" "$P"
done

# 3. fluid speech pro int8 (official ONNX, sherpa/onnx-asr parakeet layout)
F="$M/fluid-speech-pro-int8"
# TASK-1093 finding F1: the sherpa-loadable decoder is decoder.int8.onnx
# (the fused decoder_joint-model dies in sherpa's nemo path); the bench ran
# only because the right file was pulled by hand after this list failed to.
for f in encoder-model.int8.onnx encoder-model.int8.onnx.data \
         decoder.int8.onnx decoder.int8.onnx.data \
         joiner.int8.onnx joiner.int8.onnx.data vocab.txt; do
  fetch FluidVoice-Labs/fluid-speech-pro-onnx "$f" "$F"
done

# 4. rumble-2-flash int8 (qwen3_asr layout)
R="$M/rumble-2-flash-int8"
for f in conv_frontend.onnx encoder.int8.onnx decoder.int8.onnx \
         tokenizer/merges.txt tokenizer/tokenizer_config.json tokenizer/vocab.json; do
  fetch TypeWhisper/Rumble-2-Flash-sherpa-onnx-int8 "$f" "$R"
done

if [[ "$FAILED" = 1 ]]; then
  echo "INCOMPLETE: some fetches failed, do not run the bench" >> "$DL"
  exit 1
fi
echo "ALL DONE $(date)" >> "$DL"
