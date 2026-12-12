#!/usr/bin/env python3
"""Export stateless language models and verify them against the training checkpoint."""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import statistics
import tempfile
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
        for m in re.finditer(pat, data):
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


def quantize_down_projections(source: Path, dest: Path) -> None:
    """Keep FFN outputs in float. Compress only the weights for these outlier-sensitive layers."""
    m = onnx.load(source)
    graph = m.graph
    layers = [w for w in graph.initializer if list(w.dims) == [1408, 512]
              and w.data_type == onnx.TensorProto.FLOAT]
    if len(layers) != 8:
        raise ValueError(f"Expected eight FFN down projections, found {len(layers)}")
    for w in layers:
        values = onnx.numpy_helper.to_array(w)
        scales = np.maximum(np.max(np.abs(values), axis=0) / 127, np.finfo(np.float32).tiny)
        compressed = np.clip(np.rint(values / scales), -127, 127).astype(np.int8)
        inputs = [w.name + suffix for suffix in ("_int8", "_step", "_origin")]
        for param, name in zip((compressed, scales, np.zeros_like(scales, dtype=np.int8)), inputs):
            graph.initializer.append(onnx.numpy_helper.from_array(param, name))
        graph.node.insert(0, onnx.helper.make_node(
            "DequantizeLinear", inputs=inputs, outputs=[w.name], name=w.name + "_unpack", axis=1))
        graph.initializer.remove(w)
    onnx.checker.check_model(m)
    onnx.save(m, dest)



def log_probs(values: np.ndarray) -> np.ndarray:
    if not np.isfinite(values).all():
        raise ValueError("Non-finite model output")
    shifted = values.astype(np.float64) - np.max(values, axis=-1, keepdims=True)
    return shifted - np.log(np.exp(shifted).sum(axis=-1, keepdims=True))


def correction_parity(model, tokenizer, session, languages: list[str]) -> dict:
    """Compare complete-word margins on distinct typo/target pairs, in nats."""
    path = Path(__file__).with_name("plektra_public_regression_v2.jsonl")
    profiles = {f"{lang}_en" for lang in languages if lang != "en"}
    errors = []
    reversals = 0
    multi_token = 0
    seen = set()
    for line in path.read_text(encoding="utf-8").splitlines():
        case = json.loads(line)
        if case["lang_profile"] not in profiles or not case.get("should_change"):
            continue
        key = (case["context"], case["typed"], case["gold"])
        if key in seen:
            continue
        seen.add(key)
        context = tokenizer.encode(key[0], add_special_tokens=False)
        if not context:
            raise ValueError(f"Empty correction context for {case['id']}")
        scores = []
        splits = []
        for word in key[1:]:
            ids = tokenizer.encode(key[0] + " " + word, add_special_tokens=False)
            if not len(context) < len(ids) <= 256 or ids[:len(context)] != context:
                raise ValueError(f"Invalid correction token boundary for {case['id']}")
            batch = np.array([ids], dtype=np.int64)
            original = model(input_ids=torch.from_numpy(batch), use_cache=False).logits[0].numpy()
            compressed = session.run(["logits"], {"input_ids": batch})[0][0]
            if original.shape != compressed.shape or len(original) != len(ids):
                raise ValueError("Missing sequence positions in correction probe")
            rows = np.arange(len(context) - 1, len(ids) - 1)
            tokens = ids[len(context):]
            splits.append(len(tokens))
            scores.append([float(log_probs(x[rows])[np.arange(len(tokens)), tokens].sum())
                           for x in (original, compressed)])
        if max(splits) > 1:
            multi_token += 1
        reference, measured = np.subtract(scores[1], scores[0])
        errors.append(abs(float(reference - measured)))
        if abs(reference) >= 1.8 and reference * measured <= 0:
            reversals += 1
    return {"pairs": len(errors), "multi_token_pairs": multi_token, "strong_reversals": reversals,
            "margin_error_p95": float(np.percentile(errors, 95)) if errors else None}


def parity_accepted(result: dict) -> bool:
    # Preserve next-token decisions and the sum used to rank a complete word.
    # Limit p95 score error to one third of the 1.8-nat reference margin.
    corrections = result["corrections"]
    return (corrections["pairs"] >= 8 and corrections["multi_token_pairs"] >= 6
            and corrections["strong_reversals"] == 0 and corrections["margin_error_p95"] <= 0.60
            and result["positions"] > result["num_prompts"] >= 12 and result["word_scores"] >= 12
            and min(result["top1_agreement"], result["all_top1_agreement"]) >= 0.90
            and result["kl_div_mean"] <= 0.01 and result["word_score_error_p95"] <= 0.60
            and result["prefix_kl_mean"] <= 0.01)


def evaluate_parity(
    pt_model: LlamaForCausalLM,
    tokenizer: PreTrainedTokenizerFast,
    onnx_path: Path,
    prompts: list[str],
    threads: int = 2,
    languages: list[str] | None = None,
) -> dict:
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = threads
    opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    t_load0 = time.perf_counter()
    sess = ort.InferenceSession(str(onnx_path), sess_options=opts, providers=["CPUExecutionProvider"])
    load_ms = (time.perf_counter() - t_load0) * 1000.0

    final_hits, all_hits, positions = 0, 0, 0
    overlaps, kls, scores, prefix_kls, lats = [], [], [], [], []
    with torch.no_grad():
        for prompt in prompts:
            ids = tokenizer.encode(prompt, add_special_tokens=False)
            if not 2 <= len(ids) <= 256:
                continue
            batch = np.array([ids], dtype=np.int64)
            reference = pt_model(input_ids=torch.from_numpy(batch), use_cache=False).logits[0].numpy()
            t0 = time.perf_counter()
            output = sess.run(["logits"], {"input_ids": batch})[0][0]
            lats.append((time.perf_counter() - t0) * 1000.0)
            if reference.shape != output.shape:
                raise ValueError("Every input position must have a matching logit row")
            reference, output = log_probs(reference), log_probs(output)
            same = reference.argmax(-1) == output.argmax(-1)
            final_hits += int(same[-1])
            all_hits += int(same.sum())
            positions += len(ids)
            top = np.argsort(-reference[-1])[:3]
            overlaps.append(len(set(top) & set(np.argsort(-output[-1])[:3])) / 3)
            kls.extend((np.exp(reference) * (reference - output)).sum(axis=-1).tolist())

            # Score the last complete word from all preceding token positions.
            prefix = prompt.rstrip().rsplit(" ", 1)
            if len(prefix) != 2:
                continue
            ctx = tokenizer.encode(prefix[0], add_special_tokens=False)
            if not 0 < len(ctx) < len(ids) or ids[:len(ctx)] != ctx:
                continue
            at = np.arange(len(ctx) - 1, len(ids) - 1)
            word = ids[len(ctx):]
            scores.append(abs(float((reference[at, word] - output[at, word]).sum())))
            # Dynamic ranges may depend on the suffix. Measure the effect at the boundary.
            short = sess.run(["logits"], {"input_ids": batch[:, :len(ctx)]})[0][0, -1]
            before, after = log_probs(short), output[len(ctx) - 1]
            prefix_kls.append(float(np.sum(np.exp(before) * (before - after))))

        corrections = correction_parity(pt_model, tokenizer, sess, languages or ["de", "fr", "en"])

    if not scores:
        raise ValueError("No complete words in parity sample")
    result = {
        "corrections": corrections,
        "num_prompts": len(lats), "word_scores": len(scores), "positions": positions,
        "load_ms": round(load_ms, 2), "top1_agreement": final_hits / len(lats),
        "all_top1_agreement": all_hits / positions,
        "top3_overlap_at_3": statistics.mean(overlaps),
        "kl_div_mean": statistics.mean(kls), "prefix_kl_mean": statistics.mean(prefix_kls),
        "word_score_error_p95": float(np.percentile(scores, 95)),
        "cpu_p50_ms": round(statistics.median(lats), 2),
        "cpu_p95_ms": round(float(np.percentile(lats, 95)), 2),
        "size_mib": round(onnx_path.stat().st_size / (1024 * 1024), 2),
    }
    result["passed"] = parity_accepted(result)
    return result


def export_clean_int8(
    ckpt_dir: Path,
    out_onnx: Path,
    quant_mode: str = "weight_only_down",
    parity_prompts: list[str] | None = None,
    languages: list[str] | None = None,
) -> dict:
    out_onnx.parent.mkdir(parents=True, exist_ok=True)
    if not parity_prompts:
        raise ValueError("Parity prompts required before export")
    with tempfile.TemporaryDirectory(dir=out_onnx.parent) as tmp:
        staged = Path(tmp) / out_onnx.name
        result = _export(ckpt_dir, staged, quant_mode, parity_prompts, languages)
        if not result["parity"]["passed"]:
            raise ValueError(f"Quantization parity failed: {result['parity']}")
        staged.replace(out_onnx)
        return result


def _export(ckpt_dir: Path, out_onnx: Path, quant_mode: str, parity_prompts: list[str],
            languages: list[str] | None) -> dict:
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
    if quant_mode in ("matmul_nolmhead", "weight_only_down"):
        matmul_nodes = [n.name for n in m_fp32.graph.node if n.op_type in ("MatMul", "Gemm")]
        exclude = [matmul_nodes[-1]] if matmul_nodes else []
        if quant_mode == "weight_only_down":
            down = {w.name for w in m_fp32.graph.initializer if list(w.dims) == [1408, 512]}
            exclude.extend(n.name for n in m_fp32.graph.node if n.op_type == "MatMul" and n.input[1] in down)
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

    if quant_mode == "weight_only_down":
        mixed = out_onnx.parent / "_mixed.onnx"
        quantize_down_projections(int8_raw, mixed)
        int8_raw = mixed
    sanitize_info = sanitize_onnx_model(int8_raw, out_onnx)
    contract = verify_onnx_contract(out_onnx, expected_vocab=len(tokenizer))
    if not contract["all_seq_shapes_valid"]:
        raise ValueError(f"ONNX contract failed: {contract}")
    if contract["leak_count"]:
        raise ValueError("ONNX still contains local paths")

    parity = evaluate_parity(model, tokenizer, out_onnx, parity_prompts, languages=languages)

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
    p_exp.add_argument("--quant-mode", choices=["matmul_nolmhead", "weight_only_down", "embed_and_lmhead_fp32"], default="weight_only_down")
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
