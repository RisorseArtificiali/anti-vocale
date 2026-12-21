#!/usr/bin/env python3
"""Derive Anti-Vocale-compatible GigaAM-Dev decoder/joiner ONNX from the GGUF finetune.

GigaAM-Dev (MIT, alesha-pro/GigaAM-Dev-GGUF) is a GigaAM v4 fine-tune for
Russian IT/AI terminology, distributed GGUF-only. The acoustic encoder,
tokenizer and graph are frozen; exactly 8 RNN-T prediction/joint tensors were
trained. Anti-Vocale ships sherpa-onnx's split layout (decoder.onnx with a
packed prediction LSTM + joiner.onnx with transposed joint projections), so
this script maps each trained tensor into that layout and verifies EVERY
mapping exactly against the stock v4 F32 GGUF (handy-computer/
gigaam-v4-e2e-rnnt-gguf) before substituting anything.

Verified layout conventions (all proven at relative distance 0.0 against the
F32 base, TASK-1218):
  decoder.embed.weight <- pred.embed.weight          direct (identical flat layout)
  onnx::LSTM_96        <- pred.lstm.0.Wx             gate reorder [i,f,g,o] -> [i,o,f,c]
  onnx::LSTM_97        <- pred.lstm.0.Wh             same gate reorder
  onnx::LSTM_98        <- pred.lstm.0.bias           bias/2 into each [b_ih;b_hh] half,
                                                    gate-reordered like the weights
  onnx::MatMul_27      <- joint.pred.weight          TRANSPOSED
  onnx::MatMul_28      <- joint.out.weight           TRANSPOSED
  pred.bias            <- joint.pred.bias            direct
  joint_net.1.bias     <- joint.out.bias             direct
Frozen (NOT substituted, left as our stock F32): joint.enc.weight
(onnx::MatMul_26, transposed) and joint.enc.bias (enc.bias, direct).

Usage:
  python3 scripts/derive_gigaam_dev.py \
      --dev-gguf GigaAM-Dev-Q8_0.gguf \
      --base-gguf gigaam-v4-e2e-rnnt-F32.gguf \
      --stock-decoder decoder.onnx --stock-joiner joiner.onnx \
      --out-decoder decoder.dev.onnx --out-joiner joiner.dev.onnx

Dependencies (any venv): onnx, gguf, numpy.
"""
import argparse
import hashlib
from pathlib import Path

import numpy as np
import onnx
from gguf import GGMLQuantizationType, GGUFReader
from gguf.quants import dequantize
from onnx import numpy_helper

DEV_GGUF_SHA = "058bf20a7e3ad2184b25178aa4ec00fcaf6f7622d4563641521d0e98f6b7448b"
# The base F32 GGUF carries no sha pin: the layout check verifies every
# compared tensor at 0.0 relative distance, which binds its identity
# tighter than a digest would.
STOCK_DECODER_SHA = "556831dbabe2e889d1ec3cfa7e28a3e246ad675fca43639542bd2816a2e88ad2"
STOCK_JOINER_SHA = "7f827da91e0663858b729100c6ee729ed6ad767d3d5f558cae2a9eafda77bd37"

HIDDEN = 320  # LSTM hidden size; 4 gate blocks of H rows each

# torch gate order [i,f,g,o] -> onnx [i,o,f,c]: onnx block j takes torch block p[j]
TORCH_TO_ONNX_GATE_ORDER = [0, 3, 1, 2]


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(4 << 20), b""):
            h.update(block)
    return h.hexdigest()


def tensor(reader: GGUFReader, name: str) -> np.ndarray:
    t = next(x for x in reader.tensors if x.name == name)
    if t.tensor_type == GGMLQuantizationType.F32:
        return np.asarray(t.data, dtype=np.float32).reshape(-1)
    return dequantize(t.data, t.tensor_type).reshape(-1)


def gate_reorder(v: np.ndarray) -> np.ndarray:
    """torch [i,f,g,o] blocks -> onnx [i,o,f,c] blocks."""
    blocks = v.reshape(4, v.size // 4)
    return np.concatenate([blocks[j] for j in TORCH_TO_ONNX_GATE_ORDER])


def replace_initializer(model, name: str, value: np.ndarray) -> None:
    for i, init in enumerate(model.graph.initializer):
        if init.name == name:
            original = numpy_helper.to_array(init)
            if value.size != original.size:
                raise SystemExit(
                    f"{name}: value has {value.size} elements, initializer has {original.size}")
            # Keep the initializer's original SHAPE (LSTM tensors are packed
            # 3-D; onnxruntime type inference breaks on a flat replacement).
            packed = np.ascontiguousarray(
                value.reshape(original.shape), dtype=np.float32)
            model.graph.initializer[i].CopyFrom(
                numpy_helper.from_array(packed, name=name))
            return
    raise SystemExit(f"missing initializer {name}")


def relative_distance(a: np.ndarray, b: np.ndarray) -> float:
    return float(np.linalg.norm(a - b) / (np.linalg.norm(b) + 1e-9))


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dev-gguf", required=True, type=Path)
    ap.add_argument("--base-gguf", required=True, type=Path)
    ap.add_argument("--stock-decoder", required=True, type=Path)
    ap.add_argument("--stock-joiner", required=True, type=Path)
    ap.add_argument("--out-decoder", required=True, type=Path)
    ap.add_argument("--out-joiner", required=True, type=Path)
    args = ap.parse_args()

    for path, want, what in (
        (args.stock_decoder, STOCK_DECODER_SHA, "stock decoder.onnx"),
        (args.stock_joiner, STOCK_JOINER_SHA, "stock joiner.onnx"),
        (args.dev_gguf, DEV_GGUF_SHA, "GigaAM-Dev GGUF"),
    ):
        got = sha256(path)
        if got != want:
            raise SystemExit(f"{what} sha256 mismatch: got {got}, want {want}")

    base = GGUFReader(str(args.base_gguf))
    dev = GGUFReader(str(args.dev_gguf))
    dec = onnx.load(str(args.stock_decoder))
    joi = onnx.load(str(args.stock_joiner))
    D = {i.name: numpy_helper.to_array(i).reshape(-1) for i in dec.graph.initializer}
    J = {i.name: numpy_helper.to_array(i).reshape(-1) for i in joi.graph.initializer}

    # Layout verification against the F32 base: every mapping must be EXACT
    # (0.0 within float rounding) before anything is substituted. The bias
    # GGUF tensor stores the torch SUM b_ih+b_hh while our packed tensor is
    # [b_ih; b_hh] with slightly asymmetric stock halves (inference uses the
    # sum), so the bias check compares the SUM of the stock halves.
    lstm_bias_stock_sum = D["onnx::LSTM_98"].reshape(2, -1).sum(axis=0)
    checks = [
        ("pred.embed.weight", tensor(base, "pred.embed.weight"), D["decoder.embed.weight"]),
        ("pred.lstm.0.Wx", gate_reorder(tensor(base, "pred.lstm.0.Wx")), D["onnx::LSTM_96"]),
        ("pred.lstm.0.Wh", gate_reorder(tensor(base, "pred.lstm.0.Wh")), D["onnx::LSTM_97"]),
        ("pred.lstm.0.bias (sum)", gate_reorder(tensor(base, "pred.lstm.0.bias")), lstm_bias_stock_sum),
        ("joint.pred.weight", tensor(base, "joint.pred.weight").reshape(HIDDEN, HIDDEN).T.reshape(-1), J["onnx::MatMul_27"]),
        ("joint.out.weight", tensor(base, "joint.out.weight").reshape(1025, HIDDEN).T.reshape(-1), J["onnx::MatMul_28"]),
        ("joint.pred.bias", tensor(base, "joint.pred.bias"), J["pred.bias"]),
        ("joint.out.bias", tensor(base, "joint.out.bias"), J["joint_net.1.bias"]),
        # Frozen controls: must match too (proves the frozen set stays stock).
        ("joint.enc.weight (frozen)", tensor(base, "joint.enc.weight").reshape(HIDDEN, 768).T.reshape(-1), J["onnx::MatMul_26"]),
        ("joint.enc.bias (frozen)", tensor(base, "joint.enc.bias"), J["enc.bias"]),
    ]
    print("== layout verification (base F32 GGUF -> our stock ONNX; must be ~0.0) ==")
    for name, expected, stock in checks:
        d = relative_distance(expected, stock)
        status = "OK" if d < 1e-6 else "FAIL"
        print(f"  {status} {name:26s} reld={d:.9f}")
        if d >= 1e-6:
            raise SystemExit(f"layout mismatch on {name}: {d}; refusing to substitute")

    # Substitution: the 8 trained tensors only.
    replace_initializer(dec, "decoder.embed.weight",
                        tensor(dev, "pred.embed.weight"))
    replace_initializer(dec, "onnx::LSTM_96", gate_reorder(tensor(dev, "pred.lstm.0.Wx")))
    replace_initializer(dec, "onnx::LSTM_97", gate_reorder(tensor(dev, "pred.lstm.0.Wh")))
    dev_bias = gate_reorder(tensor(dev, "pred.lstm.0.bias"))
    replace_initializer(dec, "onnx::LSTM_98", np.concatenate([dev_bias / 2, dev_bias / 2]))
    replace_initializer(joi, "onnx::MatMul_27",
                        tensor(dev, "joint.pred.weight").reshape(HIDDEN, HIDDEN).T)
    replace_initializer(joi, "onnx::MatMul_28",
                        tensor(dev, "joint.out.weight").reshape(1025, HIDDEN).T)
    replace_initializer(joi, "pred.bias", tensor(dev, "joint.pred.bias"))
    replace_initializer(joi, "joint_net.1.bias", tensor(dev, "joint.out.bias"))

    onnx.checker.check_model(dec)
    onnx.checker.check_model(joi)
    onnx.save(dec, str(args.out_decoder))
    onnx.save(joi, str(args.out_joiner))
    for out in (args.out_decoder, args.out_joiner):
        print(f"wrote {out} ({out.stat().st_size} bytes) sha256={sha256(out)}")


if __name__ == "__main__":
    main()
