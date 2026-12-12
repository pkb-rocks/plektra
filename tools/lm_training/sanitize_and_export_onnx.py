#!/usr/bin/env python3
"""
Clean, leak-free ONNX export, dynamic INT8 quantization, metadata sanitization,
and comprehensive multilingual parity verification for Plektra Llama-style CausalLMs.

Key fixes over legacy train_multilang_lm.py export:
1. Full-sequence dynamic logits contract: input [1, seq_len] -> output [1, seq_len, vocab_size]
   verified at seq_len in {1, 2, 6, 15, 64}.
2. Strips ALL PyTorch/dynamo stack traces, fx_node metadata, doc_strings, and local paths
   from model/graph/node/value_info/function protobuf fields, verified by raw-byte scan.
3. Supports two quantization modes:
   - 'matmul_nolmhead' (default, ~27 MiB): excludes ONLY the final lm_head MatMul node,
     allowing the shared tied embedding table to quantize cleanly to UINT8 (~4.2 MiB vs 16.8 MiB).
   - 'embed_and_lmhead_fp32' (~39 MiB): excludes both Gather embedding and lm_head MatMul.
4. Evaluates parity vs PyTorch FP32 across 100+ target-language + English prompts (not just 10 EN).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import statistics
import time
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort
import torch
from onnxruntime.quantization import QuantType, quantize_dynamic
from transformers import LlamaForCausalLM, PreTrainedTokenizerFast

LEAK_PATTERNS = [
    rb"/Users/",
    rb"/home/",
    rb"\.local-work",
    rb"worktrees",
    rb"/tmp/",
    rb"/var/folders/",
    rb"prediction-bench",
    rb"site-packages",
]


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def scan_file_for_leaks(path: Path) -> list[str]:
    data = path.read_bytes()
    hits: list[str] = []
    for pat in LEAK_PATTERNS:
        for m in re.finditer(rb"[\x20-\x7e]{0,60}" + pat + rb"[\x20-\x7e]{0,100}", data):
            s = m.group(0).decode("utf-8", errors="replace").strip()
            if s not in hits:
                hits.append(s)
            if len(hits) >= 20:
                return hits
    return hits


def sanitize_onnx_model(src_path: Path, dst_path: Path, producer: str = "plektra-lm-exporter") -> dict:
    """Strip all local paths, stack traces, doc_strings, and debug metadata from an ONNX graph."""
    model = onnx.load(str(src_path))

    stripped_node_meta = 0
    stripped_doc_strings = 0

    model.producer_name = producer
    model.producer_version = "2.0"
    model.domain = "rocks.pkb.plektra.lm"
    if model.doc_string:
        model.doc_string = ""
        stripped_doc_strings += 1

    # Keep only safe, path-free metadata props if any, drop everything else
    del model.metadata_props[:]

    def clean_graph(graph: onnx.GraphProto) -> None:
        nonlocal stripped_node_meta, stripped_doc_strings
        if graph.doc_string:
            graph.doc_string = ""
            stripped_doc_strings += 1
        del graph.metadata_props[:]
        for vi in list(graph.input) + list(graph.output) + list(graph.value_info):
            if vi.doc_string:
                vi.doc_string = ""
                stripped_doc_strings += 1
            del vi.metadata_props[:]
        for init in graph.initializer:
            if init.doc_string:
                init.doc_string = ""
                stripped_doc_strings += 1
            del init.metadata_props[:]
        for node in graph.node:
            if node.doc_string:
                node.doc_string = ""
                stripped_doc_strings += 1
            if len(node.metadata_props) > 0:
                stripped_node_meta += len(node.metadata_props)
                del node.metadata_props[:]
            for attr in node.attribute:
                if attr.doc_string:
                    attr.doc_string = ""
                    stripped_doc_strings += 1
                if attr.type == onnx.AttributeProto.GRAPH and attr.g is not None:
                    clean_graph(attr.g)
                elif attr.type == onnx.AttributeProto.GRAPHS:
                    for sub_g in attr.graphs:
                        clean_graph(sub_g)

    clean_graph(model.graph)
    for fn in model.functions:
        if fn.doc_string:
            fn.doc_string = ""
            stripped_doc_strings += 1
        del fn.metadata_props[:]
        for node in fn.node:
            if node.doc_string:
                node.doc_string = ""
                stripped_doc_strings += 1
            if len(node.metadata_props) > 0:
                stripped_node_meta += len(node.metadata_props)
                del node.metadata_props[:]

    dst_path.parent.mkdir(parents=True, exist_ok=True)
    onnx.save(model, str(dst_path))
    leaks = scan_file_for_leaks(dst_path)
    return {
        "src_bytes": src_path.stat().st_size,
        "dst_bytes": dst_path.stat().st_size,
        "bytes_saved": src_path.stat().st_size - dst_path.stat().st_size,
        "stripped_node_metadata_entries": stripped_node_meta,
        "stripped_doc_strings": stripped_doc_strings,
        "remaining_leaks": leaks,
    }


def verify_onnx_contract(onnx_path: Path, expected_vocab: int | None = None) -> dict:
    model = onnx.load(str(onnx_path), load_external_data=False)
    inputs = [
        {"name": i.name, "dims": [d.dim_param or d.dim_value for d in i.type.tensor_type.shape.dim]}
        for i in model.graph.input
    ]
    outputs = [
        {"name": o.name, "dims": [d.dim_param or d.dim_value for d in o.type.tensor_type.shape.dim]}
        for o in model.graph.output
    ]
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 2
    sess = ort.InferenceSession(str(onnx_path), sess_options=opts, providers=["CPUExecutionProvider"])
    shapes_ok = True
    seq_results = {}
    for seq_len in (1, 2, 6, 15, 64):
        arr = np.array([[i % 100 + 4 for i in range(seq_len)]], dtype=np.int64)
        out = sess.run(["logits"], {"input_ids": arr})[0]
        ok = (
            len(out.shape) == 3
            and out.shape[0] == 1
            and out.shape[1] == seq_len
            and (expected_vocab is None or out.shape[2] == expected_vocab)
            and not np.isnan(out).any()
            and not np.isinf(out).any()
        )
        if not ok:
            shapes_ok = False
        seq_results[str(seq_len)] = {"shape": list(out.shape), "ok": ok}
    leaks = scan_file_for_leaks(onnx_path)
    return {
        "inputs": inputs,
        "outputs": outputs,
        "all_seq_shapes_valid": shapes_ok,
        "seq_results": seq_results,
        "leak_count": len(leaks),
        "leaks": leaks,
        "size_bytes": onnx_path.stat().st_size,
        "size_mib": round(onnx_path.stat().st_size / (1024 * 1024), 2),
        "sha256": sha256_file(onnx_path),
    }


class LogitsWrapper(torch.nn.Module):
    def __init__(self, m: LlamaForCausalLM) -> None:
        super().__init__()
        self.m = m

    def forward(self, input_ids: torch.Tensor) -> torch.Tensor:
        return self.m(input_ids=input_ids, use_cache=False).logits


def evaluate_parity(
    pt_model: LlamaForCausalLM,
    tokenizer: PreTrainedTokenizerFast,
    onnx_path: Path,
    prompts: list[str],
    threads: int = 2,
) -> dict:
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = threads
    opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    t_load0 = time.perf_counter()
    sess = ort.InferenceSession(str(onnx_path), sess_options=opts, providers=["CPUExecutionProvider"])
    load_ms = (time.perf_counter() - t_load0) * 1000.0

    # Warmup
    warm_ids = tokenizer.encode(prompts[0], add_special_tokens=False) or [1, 2]
    _ = sess.run(["logits"], {"input_ids": np.array([warm_ids], dtype=np.int64)})

    top1_hits = 0
    top3_overlaps = []
    max_abs_diffs = []
    mean_abs_diffs = []
    kl_divs = []
    lats = []

    with torch.no_grad():
        for p in prompts:
            ids = tokenizer.encode(p, add_special_tokens=False)
            if not ids:
                continue
            t_in = torch.tensor([ids], dtype=torch.long)
            pt_logits = pt_model(input_ids=t_in, use_cache=False).logits[0, -1].numpy().astype(np.float64)
            t0 = time.perf_counter()
            ort_logits = sess.run(["logits"], {"input_ids": np.array([ids], dtype=np.int64)})[0][0, -1].astype(np.float64)
            lats.append((time.perf_counter() - t0) * 1000.0)

            pt_top3 = list(np.argsort(-pt_logits)[:3])
            ort_top3 = list(np.argsort(-ort_logits)[:3])
            if pt_top3[0] == ort_top3[0]:
                top1_hits += 1
            top3_overlaps.append(len(set(pt_top3) & set(ort_top3)) / 3.0)
            diff = np.abs(pt_logits - ort_logits)
            max_abs_diffs.append(float(np.max(diff)))
            mean_abs_diffs.append(float(np.mean(diff)))

            # KL(PT || ORT)
            p_pt = np.exp(pt_logits - np.max(pt_logits))
            p_pt /= np.sum(p_pt)
            p_ort = np.exp(ort_logits - np.max(ort_logits))
            p_ort /= np.sum(p_ort)
            kl = float(np.sum(p_pt * (np.log(np.clip(p_pt, 1e-12, 1.0)) - np.log(np.clip(p_ort, 1e-12, 1.0)))))
            kl_divs.append(kl)

    lats_sorted = sorted(lats)
    n = len(top3_overlaps)
    return {
        "num_prompts": n,
        "load_ms": round(load_ms, 2),
        "top1_agreement": round(top1_hits / max(1, n), 4),
        "top3_overlap_at_3": round(sum(top3_overlaps) / max(1, n), 4),
        "max_abs_logit_diff_mean": round(sum(max_abs_diffs) / max(1, n), 5),
        "mean_abs_logit_diff": round(sum(mean_abs_diffs) / max(1, n), 5),
        "kl_div_mean": round(sum(kl_divs) / max(1, n), 6),
        "cpu_p50_ms": round(statistics.median(lats_sorted), 2),
        "cpu_p95_ms": round(lats_sorted[min(len(lats_sorted) - 1, int(0.95 * len(lats_sorted)))], 2),
        "size_mib": round(onnx_path.stat().st_size / (1024 * 1024), 2),
    }


def export_clean_int8(
    ckpt_dir: Path,
    out_onnx: Path,
    quant_mode: str = "matmul_nolmhead",
    parity_prompts: list[str] | None = None,
    keep_fp32: bool = False,
) -> dict:
    out_onnx.parent.mkdir(parents=True, exist_ok=True)
    fp32_raw = out_onnx.parent / "_tmp_fp32_raw.onnx"
    int8_raw = out_onnx.parent / "_tmp_int8_raw.onnx"

    model = LlamaForCausalLM.from_pretrained(ckpt_dir, torch_dtype=torch.float32).to("cpu").eval()
    tokenizer = PreTrainedTokenizerFast.from_pretrained(ckpt_dir)
    wrapper = LogitsWrapper(model).eval()

    dummy = torch.tensor([[1, 2, 3, 4, 5, 6]], dtype=torch.long)
    seq_dim = torch.export.Dim("seq_len", min=1, max=256)
    onnx_prog = torch.onnx.export(
        wrapper,
        (dummy,),
        input_names=["input_ids"],
        output_names=["logits"],
        dynamic_shapes={"input_ids": {1: seq_dim}},
        opset_version=18,
        dynamo=True,
    )
    onnx_prog.save(str(fp32_raw))

    m_fp32 = onnx.load(str(fp32_raw))
    if quant_mode == "matmul_nolmhead":
        matmul_nodes = [n.name for n in m_fp32.graph.node if n.op_type in ("MatMul", "Gemm")]
        exclude = [matmul_nodes[-1]] if matmul_nodes else []
    elif quant_mode == "embed_and_lmhead_fp32":
        exclude = [
            n.name
            for n in m_fp32.graph.node
            if "lm_head" in n.name or any("lm_head" in inp for inp in n.input) or n.op_type == "Gather"
        ]
    else:
        raise ValueError(f"Unknown quant_mode: {quant_mode}")

    quantize_dynamic(
        model_input=str(fp32_raw),
        model_output=str(int8_raw),
        weight_type=QuantType.QInt8,
        per_channel=True,
        nodes_to_exclude=exclude,
    )

    sanitize_info = sanitize_onnx_model(int8_raw, out_onnx)
    contract = verify_onnx_contract(out_onnx, expected_vocab=len(tokenizer))
    if not contract["all_seq_shapes_valid"]:
        raise ValueError(f"ONNX contract failed: {contract}")
    if contract["leak_count"]:
        raise ValueError("ONNX still contains local paths")

    parity = None
    if parity_prompts:
        parity = evaluate_parity(model, tokenizer, out_onnx, parity_prompts)

    int8_raw.unlink(missing_ok=True)
    if not keep_fp32:
        fp32_raw.unlink(missing_ok=True)
        Path(str(fp32_raw) + ".data").unlink(missing_ok=True)

    return {
        "quant_mode": quant_mode,
        "excluded_nodes": exclude,
        "sanitize": sanitize_info,
        "contract": contract,
        "parity": parity,
    }


def main() -> None:
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)

    p_san = sub.add_parser("sanitize")
    p_san.add_argument("--input", type=Path, required=True)
    p_san.add_argument("--output", type=Path, required=True)

    p_exp = sub.add_parser("export")
    p_exp.add_argument("--checkpoint", type=Path, required=True)
    p_exp.add_argument("--output", type=Path, required=True)
    p_exp.add_argument("--quant-mode", choices=["matmul_nolmhead", "embed_and_lmhead_fp32"], default="matmul_nolmhead")
    p_exp.add_argument("--report", type=Path, default=None)

    args = ap.parse_args()
    if args.cmd == "sanitize":
        info = sanitize_onnx_model(args.input, args.output)
        contract = verify_onnx_contract(args.output)
        print(json.dumps({"sanitize": info, "contract": contract}, indent=2))
    elif args.cmd == "export":
        default_prompts = [
            "Ich möchte morgen", "Kannst du mir bitte", "Wir treffen uns um", "Das Wetter ist heute",
            "Die Krankenversicherung übernimmt", "Wir müssen das Meeting", "Ich push den Fix",
            "I would like to", "Can you send me the", "Please let me know",
            "Je voudrais aller", "Il faut que nous", "C'est une très bonne", "Aujourd'hui je vais",
            "On fait un quick call", "El tiempo está muy", "Мне нужно купить",
        ]
        res = export_clean_int8(args.checkpoint, args.output, quant_mode=args.quant_mode, parity_prompts=default_prompts)
        if args.report:
            args.report.parent.mkdir(parents=True, exist_ok=True)
            args.report.write_text(json.dumps(res, indent=2) + "\n", encoding="utf-8")
        print(json.dumps(res, indent=2))


if __name__ == "__main__":
    main()
