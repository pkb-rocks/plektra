#!/usr/bin/env python3
"""Export a CausalLM checkpoint to ONNX (FP32 + INT8 dynamic quant) and verify runtime parity."""

from __future__ import annotations

import argparse
import json
import statistics
import time
from datetime import datetime, timezone
from pathlib import Path

import numpy as np
import onnxruntime as ort
from onnxruntime.quantization import QuantType, quantize_dynamic
import torch
from transformers import AutoModelForCausalLM, AutoTokenizer


class LogitsOnlyWrapper(torch.nn.Module):
    def __init__(self, model: torch.nn.Module) -> None:
        super().__init__()
        self.model = model

    def forward(self, input_ids: torch.Tensor) -> torch.Tensor:
        out = self.model(input_ids=input_ids, use_cache=False)
        return out.logits


def measure_ort_session(onnx_path: Path, sample_inputs: list[np.ndarray]) -> dict:
    t0 = time.perf_counter()
    sess_opts = ort.SessionOptions()
    sess_opts.intra_op_num_threads = 4
    sess_opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    sess = ort.InferenceSession(str(onnx_path), sess_options=sess_opts, providers=["CPUExecutionProvider"])
    load_ms = (time.perf_counter() - t0) * 1000.0

    # Warmup
    _ = sess.run(["logits"], {"input_ids": sample_inputs[0]})

    latencies = []
    all_logits = []
    for arr in sample_inputs:
        t1 = time.perf_counter()
        out = sess.run(["logits"], {"input_ids": arr})[0]
        latencies.append((time.perf_counter() - t1) * 1000.0)
        all_logits.append(out[0, -1, :])

    latencies_sorted = sorted(latencies)
    p50 = statistics.median(latencies_sorted)
    p95 = latencies_sorted[min(len(latencies_sorted) - 1, int(0.95 * len(latencies_sorted)))]
    return {
        "size_mib": round(onnx_path.stat().st_size / (1024 * 1024), 2),
        "load_ms": round(load_ms, 2),
        "latency_p50_ms": round(p50, 2),
        "latency_p95_ms": round(p95, 2),
        "last_logits": all_logits,
    }


def compare_logits(ref_logits: list[np.ndarray], cand_logits: list[np.ndarray]) -> dict:
    top1_match = 0
    top3_overlap = []
    max_abs_diffs = []
    for r, c in zip(ref_logits, cand_logits):
        r_top1 = int(np.argmax(r))
        c_top1 = int(np.argmax(c))
        if r_top1 == c_top1:
            top1_match += 1
        r_top3 = set(np.argsort(r)[-3:].tolist())
        c_top3 = set(np.argsort(c)[-3:].tolist())
        top3_overlap.append(len(r_top3 & c_top3) / 3.0)
        max_abs_diffs.append(float(np.max(np.abs(r - c))))
    return {
        "top1_agreement": round(top1_match / max(1, len(ref_logits)), 4),
        "top3_overlap_at_3": round(sum(top3_overlap) / max(1, len(top3_overlap)), 4),
        "max_abs_logit_diff_mean": round(sum(max_abs_diffs) / max(1, len(max_abs_diffs)), 5),
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--checkpoint", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    args = parser.parse_args()

    args.out_dir.mkdir(parents=True, exist_ok=True)
    tokenizer = AutoTokenizer.from_pretrained(args.checkpoint)
    model = AutoModelForCausalLM.from_pretrained(
        args.checkpoint,
        dtype=torch.float32,
        attn_implementation="eager",
    ).eval().cpu()
    wrapper = LogitsOnlyWrapper(model).eval()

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
    encoded = [tokenizer.encode(p, add_special_tokens=False) for p in prompts]
    np_inputs = [np.array([ids], dtype=np.int64) for ids in encoded]

    # PyTorch CPU reference
    pt_logits = []
    with torch.no_grad():
        for arr in np_inputs:
            logits = wrapper(torch.from_numpy(arr)).numpy()[0, -1, :]
            pt_logits.append(logits)

    fp32_onnx = args.out_dir / "model_fp32.onnx"
    int8_onnx = args.out_dir / "model_int8.onnx"

    dummy = torch.from_numpy(np_inputs[0])
    print(f"Exporting ONNX FP32 to {fp32_onnx}...")
    seq_dim = torch.export.Dim("seq", min=1, max=256)
    onnx_prog = torch.onnx.export(
        wrapper,
        (dummy,),
        input_names=["input_ids"],
        output_names=["logits"],
        dynamic_shapes={"input_ids": {1: seq_dim}},
        opset_version=18,
        dynamo=True,
    )
    onnx_prog.save(str(fp32_onnx))

    print(f"Quantizing ONNX INT8 to {int8_onnx}...")
    quantize_dynamic(
        model_input=str(fp32_onnx),
        model_output=str(int8_onnx),
        weight_type=QuantType.QUInt8,
    )

    fp32_res = measure_ort_session(fp32_onnx, np_inputs)
    int8_res = measure_ort_session(int8_onnx, np_inputs)

    report = {
        "timestamp_utc": datetime.now(timezone.utc).isoformat(),
        "checkpoint": str(args.checkpoint),
        "num_prompts": len(prompts),
        "fp32": {
            "path": str(fp32_onnx),
            "size_mib": fp32_res["size_mib"],
            "load_ms": fp32_res["load_ms"],
            "latency_p50_ms": fp32_res["latency_p50_ms"],
            "latency_p95_ms": fp32_res["latency_p95_ms"],
            "parity_vs_pytorch": compare_logits(pt_logits, fp32_res["last_logits"]),
        },
        "int8": {
            "path": str(int8_onnx),
            "size_mib": int8_res["size_mib"],
            "load_ms": int8_res["load_ms"],
            "latency_p50_ms": int8_res["latency_p50_ms"],
            "latency_p95_ms": int8_res["latency_p95_ms"],
            "parity_vs_pytorch": compare_logits(pt_logits, int8_res["last_logits"]),
        },
    }
    (args.out_dir / "onnx_parity_report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
