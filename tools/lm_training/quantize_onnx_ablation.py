#!/usr/bin/env python3
"""Test mobile-friendly ONNX quantization variants (QInt8 excl. lm_head, INT4 MatMulNBits) for parity & speed."""

from __future__ import annotations

import argparse
import json
import statistics
import time
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort
from onnxruntime.quantization import QuantType, quantize_dynamic
from onnxruntime.quantization.matmul_nbits_quantizer import MatMulNBitsQuantizer
from transformers import AutoTokenizer


def eval_onnx(onnx_path: Path, sample_inputs: list[np.ndarray], ref_logits: list[np.ndarray]) -> dict:
    t0 = time.perf_counter()
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 4
    opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    sess = ort.InferenceSession(str(onnx_path), sess_options=opts, providers=["CPUExecutionProvider"])
    load_ms = (time.perf_counter() - t0) * 1000.0
    _ = sess.run(["logits"], {"input_ids": sample_inputs[0]})

    latencies = []
    top1_ok = 0
    top3_jacc = []
    max_diffs = []
    for arr, ref in zip(sample_inputs, ref_logits):
        t1 = time.perf_counter()
        out = sess.run(["logits"], {"input_ids": arr})[0][0, -1, :]
        latencies.append((time.perf_counter() - t1) * 1000.0)
        if int(np.argmax(out)) == int(np.argmax(ref)):
            top1_ok += 1
        r3 = set(np.argsort(ref)[-3:].tolist())
        c3 = set(np.argsort(out)[-3:].tolist())
        top3_jacc.append(len(r3 & c3) / 3.0)
        max_diffs.append(float(np.max(np.abs(out - ref))))

    latencies.sort()
    total_bytes = onnx_path.stat().st_size
    ext_data = Path(str(onnx_path) + ".data")
    if ext_data.exists():
        total_bytes += ext_data.stat().st_size
    return {
        "path": str(onnx_path),
        "size_mib": round(total_bytes / (1024 * 1024), 2),
        "load_ms": round(load_ms, 2),
        "latency_p50_ms": round(statistics.median(latencies), 2),
        "latency_p95_ms": round(latencies[min(len(latencies) - 1, int(0.95 * len(latencies)))], 2),
        "top1_agreement": round(top1_ok / len(sample_inputs), 4),
        "top3_overlap_at_3": round(sum(top3_jacc) / len(top3_jacc), 4),
        "max_abs_logit_diff_mean": round(sum(max_diffs) / len(max_diffs), 5),
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--checkpoint", type=Path, required=True)
    parser.add_argument("--fp32-onnx", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    args = parser.parse_args()

    args.out_dir.mkdir(parents=True, exist_ok=True)
    tokenizer = AutoTokenizer.from_pretrained(args.checkpoint)
    prompts = [
        "Ich möchte morgen",
        "Kannst du mir bitte",
        "Wir treffen uns um",
        "Das Wetter ist heute",
        "I would like to",
        "Can you send me the",
        "We should meet at",
        "Please check the",
        "Übergrößengeschäft öffnen wir",
        "Ich bin gleich im Call und",
    ]
    np_inputs = [np.array([tokenizer.encode(p, add_special_tokens=False)], dtype=np.int64) for p in prompts]

    # Reference FP32 ONNX logits (already proven 1.0/1.0 vs PyTorch)
    ref_sess = ort.InferenceSession(str(args.fp32_onnx), providers=["CPUExecutionProvider"])
    ref_logits = [ref_sess.run(["logits"], {"input_ids": arr})[0][0, -1, :] for arr in np_inputs]

    results = {}

    # 1. Per-channel QInt8 excluding last MatMul (lm_head)
    model_proto = onnx.load(str(args.fp32_onnx))
    matmul_nodes = [n.name for n in model_proto.graph.node if n.op_type in ("MatMul", "Gemm")]
    exclude_last = [matmul_nodes[-1]] if matmul_nodes else []
    qint8_path = args.out_dir / "model_qint8_perchannel_nolmhead.onnx"
    quantize_dynamic(
        model_input=str(args.fp32_onnx),
        model_output=str(qint8_path),
        weight_type=QuantType.QInt8,
        per_channel=True,
        nodes_to_exclude=exclude_last,
    )
    results["qint8_perchannel_nolmhead"] = eval_onnx(qint8_path, np_inputs, ref_logits)

    # 2. INT4 blockwise weight-only MatMulNBits (block_size=32, symmetric=True)
    int4_path = args.out_dir / "model_int4_block32.onnx"
    quant = MatMulNBitsQuantizer(
        model=str(args.fp32_onnx),
        bits=4,
        block_size=32,
        is_symmetric=True,
    )
    quant.process()
    quant.model.save_model_to_file(str(int4_path), use_external_data_format=False)
    results["int4_block32"] = eval_onnx(int4_path, np_inputs, ref_logits)

    # 3. INT8 blockwise weight-only MatMulNBits (block_size=32, symmetric=True)
    int8_nb_path = args.out_dir / "model_int8_block32.onnx"
    quant8 = MatMulNBitsQuantizer(
        model=str(args.fp32_onnx),
        bits=8,
        block_size=32,
        is_symmetric=True,
    )
    quant8.process()
    quant8.model.save_model_to_file(str(int8_nb_path), use_external_data_format=False)
    results["int8_block32"] = eval_onnx(int8_nb_path, np_inputs, ref_logits)

    out_json = args.out_dir / "quant_ablation_report.json"
    out_json.write_text(json.dumps(results, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(results, indent=2))


if __name__ == "__main__":
    main()
