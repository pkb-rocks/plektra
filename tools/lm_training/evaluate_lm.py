#!/usr/bin/env python3
"""Measure standalone ONNX quality and CPU latency on fixed prompts.

These scores compare models with the same candidate sets. The Android suggestion
controller makes additional dictionary, language, timing and replacement decisions.
"""
from __future__ import annotations

import argparse
import json
import math
import os
import re
import statistics
import time
from pathlib import Path

import numpy as np
import onnxruntime as ort
import psutil
import tokenizers
from tokenizers import Tokenizer

REG_PATH = Path(__file__).with_name("plektra_public_regression_v2.jsonl")
CLEAN_WORD_RE = re.compile(r"^[^\W\d_]+(?:'[^\W\d_]+)?$", re.UNICODE)


class KotlinParityTokenizer:
    """Use the same special tokens and word spans as the Android scorer."""

    def __init__(self, tok_json_path: Path) -> None:
        raw = json.loads(tok_json_path.read_text(encoding="utf-8"))
        self.tok = Tokenizer.from_file(str(tok_json_path))
        vocab = raw.get("model", {}).get("vocab", {})
        added = {a["content"]: a["id"] for a in raw.get("added_tokens", [])}
        all_tok = dict(vocab)
        all_tok.update(added)
        self.vocab_size = max(all_tok.values()) + 1

        def special(name: str) -> int:
            if f"<|{name}|>" in all_tok:
                return all_tok[f"<|{name}|>"]
            return all_tok[f"<{name}>"]

        self.eos_id = special("eos")
        self.bos_id = all_tok.get("<|bos|>", all_tok.get("<bos>", self.eos_id))
        self.filtered_ids = {a["id"] for a in raw.get("added_tokens", []) if a.get("special")}
        self.filtered_ids.update({self.bos_id, self.eos_id, special("pad"), special("unk")})

        self.id_to_decoded = {}
        self.boundary_mask = np.zeros(self.vocab_size, dtype=bool)
        for i in range(self.vocab_size):
            if i in self.filtered_ids:
                self.id_to_decoded[i] = ""
                if i == self.eos_id:
                    self.boundary_mask[i] = True
            else:
                dec = self.tok.decode([i], skip_special_tokens=False)
                self.id_to_decoded[i] = dec
                if dec and (dec[0].isspace() or dec[0] in ".,!?;:)]}\"»…—–/"):
                    self.boundary_mask[i] = True

    def encode(self, text: str) -> list[int]:
        if not text:
            return []
        return self.tok.encode(text, add_special_tokens=False).ids

    def decode_token(self, token_id: int) -> str:
        return self.id_to_decoded.get(token_id, "")

    def word_token_span(self, context: str, word: str, max_total_tokens: int = 64) -> tuple[list[int], int]:
        if not word or max_total_tokens < 2:
            return [], 0
        ctx_clean = context.rstrip()
        if ctx_clean:
            ctx_ids = self.encode(ctx_clean)
            full_ids = self.encode(f"{ctx_clean} {word}")
            lcp = 0
            while lcp < len(ctx_ids) and lcp < len(full_ids) and ctx_ids[lcp] == full_ids[lcp]:
                lcp += 1
            ctx_len = lcp
        else:
            word_ids = self.encode(word)
            full_ids = [self.bos_id] + word_ids
            ctx_len = 1

        word_len = len(full_ids) - ctx_len
        if word_len <= 0 or word_len > max_total_tokens - 1:
            return [], 0

        if len(full_ids) <= max_total_tokens:
            if ctx_len >= 1:
                return full_ids, ctx_len
            return [self.bos_id] + full_ids[ctx_len:], 1

        avail_ctx = max_total_tokens - word_len
        kept_ctx = min(ctx_len, avail_ctx)
        if kept_ctx >= 1:
            trim = ctx_len - kept_ctx
            return full_ids[trim:ctx_len] + full_ids[ctx_len:], kept_ctx
        return [self.bos_id] + full_ids[ctx_len:], 1


def log_prob_of(logits: np.ndarray, target_id: int) -> float:
    if target_id < 0 or target_id >= logits.shape[0]:
        return -20.0
    m = float(np.max(logits))
    lse = m + math.log(float(np.sum(np.exp(logits.astype(np.float64) - m))))
    return float(logits[target_id]) - lse


def softmax_np(logits: np.ndarray) -> np.ndarray:
    x = logits.astype(np.float64)
    x = x - np.max(x)
    e = np.exp(x)
    return e / np.sum(e)


def score_word_onnx(sess: ort.InferenceSession, tok: KotlinParityTokenizer, context: str, word: str) -> tuple[float | None, float | None, float]:
    full_ids, ctx_len = tok.word_token_span(context, word, max_total_tokens=64)
    if not full_ids or ctx_len <= 0 or ctx_len >= len(full_ids):
        return None, None, 0.0
    arr = np.array([full_ids], dtype=np.int64)
    t0 = time.perf_counter()
    logits = sess.run(["logits"], {"input_ids": arr})[0]
    dt_ms = (time.perf_counter() - t0) * 1000.0
    if logits.ndim != 3 or logits.shape[1] != len(full_ids):
        return None, None, dt_ms
    total_lp = 0.0
    for pos in range(ctx_len, len(full_ids)):
        total_lp += log_prob_of(logits[0, pos - 1], full_ids[pos])
    # Reuse the last row to compare scoring with and without a word boundary.
    last_probs = softmax_np(logits[0, len(full_ids) - 1])
    boundary_prob = float(np.sum(last_probs[tok.boundary_mask]))
    boundary_lp = total_lp + math.log(max(boundary_prob, 1e-12))
    return total_lp, boundary_lp, dt_ms


def predict_next_words_onnx(sess: ort.InferenceSession, tok: KotlinParityTokenizer, context: str, limit: int = 3) -> tuple[list[tuple[str, float]], float]:
    ctx_clean = context.rstrip()
    ids = tok.encode(ctx_clean)
    if not ids:
        return [], 0.0
    if len(ids) > 64:
        ids = ids[-64:]
    if len(ids) == 1:
        ids = [tok.bos_id, ids[0]]
    arr = np.array([ids], dtype=np.int64)
    t0 = time.perf_counter()
    logits = sess.run(["logits"], {"input_ids": arr})[0]
    dt_ms = (time.perf_counter() - t0) * 1000.0
    if logits.ndim != 3 or logits.shape[1] != len(ids):
        return [], dt_ms
    last_logits = logits[0, -1]
    probs = softmax_np(last_logits)
    top_ids = np.argsort(-probs)[:40]
    out: list[tuple[str, float]] = []
    seen = set()
    for tid in top_ids:
        piece = tok.decode_token(int(tid))
        if not piece.startswith(" "):
            continue
        w = piece.strip()
        if len(w) < 2 or not CLEAN_WORD_RE.match(w):
            continue
        if w not in seen:
            seen.add(w)
            out.append((w, float(probs[int(tid)])))
            if len(out) >= limit:
                break
    return out, dt_ms


def eval_heldout_ppl(sess: ort.InferenceSession, tok: KotlinParityTokenizer, heldout_paths: list[Path], max_docs_per_stratum: int = 120) -> dict:
    by_stratum: dict[str, list[str]] = {}
    for p in heldout_paths:
        with p.open("r", encoding="utf-8") as f:
            for line in f:
                if not line.strip():
                    continue
                row = json.loads(line)
                st = row["stratum"]
                lst = by_stratum.setdefault(st, [])
                if len(lst) < max_docs_per_stratum:
                    lst.append(row["text"])

    results = {}
    for st, texts in sorted(by_stratum.items()):
        total_nll = 0.0
        total_toks = 0
        total_chars = 0
        failed_docs = 0
        for txt in texts:
            ids = tok.encode(txt)
            if len(ids) < 2:
                failed_docs += 1
                continue
            if len(ids) > 255:
                raise ValueError("Held-out sentence exceeds the model context")
            seq = [tok.eos_id] + ids
            arr = np.array([seq], dtype=np.int64)
            logits = sess.run(["logits"], {"input_ids": arr})[0]
            if logits.ndim != 3 or logits.shape[1] != len(seq):
                failed_docs += 1
                continue
            # Vectorized log-softmax for speed
            l_pred = logits[0, :-1, :].astype(np.float64)
            m = np.max(l_pred, axis=-1, keepdims=True)
            lse = m + np.log(np.sum(np.exp(l_pred - m), axis=-1, keepdims=True))
            targets = np.array(seq[1:], dtype=np.int64)
            nll = -(l_pred[np.arange(len(targets)), targets] - lse[:, 0])
            total_nll += float(np.sum(nll))
            total_toks += len(targets)
            total_chars += len(txt)
        if total_toks == 0:
            results[st] = {"ppl": None, "bpc": None, "docs": len(texts), "failed_docs": failed_docs}
        else:
            avg_nll = total_nll / total_toks
            # Bits per character allow comparisons across tokenizers.
            bpc = (total_nll / math.log(2.0)) / max(1, total_chars)
            results[st] = {
                "ppl": round(math.exp(min(avg_nll, 20.0)), 3),
                "bpc": round(bpc, 4),
                "tok_per_doc": round(total_toks / max(1, len(texts) - failed_docs), 2),
                "docs": len(texts),
                "failed_docs": failed_docs,
            }
    return results


def eval_regression_suite(sess: ort.InferenceSession, tok: KotlinParityTokenizer, languages: list[str]) -> dict:
    cases = [json.loads(line) for line in REG_PATH.read_text(encoding="utf-8").splitlines() if line.strip()]
    lang_set = set(languages)

    # Select applicable cases for this model's language set
    applicable = []
    for c in cases:
        lp = c["lang_profile"]
        req_langs = set(lp.split("_"))
        if req_langs.issubset(lang_set):
            applicable.append(c)

    rerank_stats: dict[str, dict] = {}
    etype_stats: dict[str, dict] = {}
    nw_stats: dict[str, dict] = {}
    score_lats: list[float] = []
    rerank_times: dict[int, list[float]] = {}
    possible_words = {piece.strip().lower() for piece in tok.id_to_decoded.values()
                      if piece.startswith(" ") and len(piece.strip()) >= 2 and CLEAN_WORD_RE.match(piece.strip())}

    def init_rec(should_change: bool) -> dict:
        return {
            "n": 0, "scored": 0, "should_change": should_change,
            "gold_top1": 0, "gold_top1_boundary": 0,
            "lm_prefers_gold": 0, "lm_prefers_gold_boundary": 0,
            "delta_ge_1_8": 0, "delta_ge_1_8_boundary": 0,
            "unchanged_preferred": 0, "unchanged_preferred_boundary": 0,
            "no_false_autoreplace": 0, "no_false_autoreplace_boundary": 0,
            "deltas": [], "deltas_boundary": [], "failures": [],
        }

    for c in applicable:
        cat = c["category"]
        if c["task"] == "rerank":
            rec = rerank_stats.setdefault(cat, init_rec(c["should_change"]))
            et_key = f"{cat}/{c['error_type']}"
            et_rec = etype_stats.setdefault(et_key, init_rec(c["should_change"]))
            rec["n"] += 1
            et_rec["n"] += 1
            t_case0 = time.perf_counter()
            lp_typed, blp_typed, lat_t = score_word_onnx(sess, tok, c["context"], c["typed"])
            if lp_typed is None or blp_typed is None:
                rec["failures"].append({"id": c["id"], "reason": "unscoreable_or_shape_mismatch"})
                continue
            score_lats.append(lat_t)
            cands = [c["gold"]] + [d for d in c["distractors"] if d != c["gold"] and d != c["typed"]]
            if not c["should_change"]:
                cands = [d for d in c["distractors"] if d != c["typed"]]

            cand_scores = {}
            cand_bscores = {}
            failed = False
            for w in list(dict.fromkeys(cands))[:3]:
                lp_w, blp_w, lat_w = score_word_onnx(sess, tok, c["context"], w)
                if lp_w is None or blp_w is None:
                    failed = True
                    break
                score_lats.append(lat_w)
                cand_scores[w] = lp_w
                cand_bscores[w] = blp_w
            if failed:
                rec["failures"].append({"id": c["id"], "reason": "cand_unscoreable"})
                continue
            rerank_times.setdefault(1 + len(cand_scores), []).append((time.perf_counter() - t_case0) * 1000.0)
            for target_rec in (rec, et_rec):
                target_rec["scored"] += 1
                if c["should_change"]:
                    gold_lp = cand_scores[c["gold"]]
                    gold_blp = cand_bscores[c["gold"]]
                    delta = gold_lp - lp_typed
                    bdelta = gold_blp - blp_typed
                    target_rec["deltas"].append(delta)
                    target_rec["deltas_boundary"].append(bdelta)
                    best_cand = max(cand_scores.items(), key=lambda kv: kv[1])[0]
                    best_bcand = max(cand_bscores.items(), key=lambda kv: kv[1])[0]
                    if best_cand == c["gold"] and gold_lp > lp_typed:
                        target_rec["gold_top1"] += 1
                    elif target_rec is rec and len(rec["failures"]) < 8:
                        rec["failures"].append({
                            "id": c["id"], "typed": c["typed"], "gold": c["gold"],
                            "best": best_cand, "best_boundary": best_bcand,
                            "delta": round(delta, 2), "bdelta": round(bdelta, 2),
                        })
                    if best_bcand == c["gold"] and gold_blp > blp_typed:
                        target_rec["gold_top1_boundary"] += 1
                    if delta > 0.0:
                        target_rec["lm_prefers_gold"] += 1
                    if bdelta > 0.0:
                        target_rec["lm_prefers_gold_boundary"] += 1
                    if delta >= 1.8:
                        target_rec["delta_ge_1_8"] += 1
                    if bdelta >= 1.8:
                        target_rec["delta_ge_1_8_boundary"] += 1
                else:
                    max_dist_w, max_dist_lp = max(cand_scores.items(), key=lambda kv: kv[1])
                    max_bdist_w, max_bdist_lp = max(cand_bscores.items(), key=lambda kv: kv[1])
                    worst_delta = max_dist_lp - lp_typed
                    worst_bdelta = max_bdist_lp - blp_typed
                    target_rec["deltas"].append(-worst_delta)
                    target_rec["deltas_boundary"].append(-worst_bdelta)
                    if worst_delta <= 0.0:
                        target_rec["unchanged_preferred"] += 1
                    elif target_rec is rec and len(rec["failures"]) < 8:
                        rec["failures"].append({
                            "id": c["id"], "typed": c["typed"],
                            "distractor_beat": max_dist_w, "dist_delta": round(worst_delta, 2),
                            "bdist_beat": max_bdist_w, "bdist_delta": round(worst_bdelta, 2),
                        })
                    if worst_bdelta <= 0.0:
                        target_rec["unchanged_preferred_boundary"] += 1
                    if worst_delta < 1.8:
                        target_rec["no_false_autoreplace"] += 1
                    if worst_bdelta < 1.8:
                        target_rec["no_false_autoreplace_boundary"] += 1

        elif c["task"] == "next_word":
            rec = nw_stats.setdefault(cat, {"n": 0, "top1": 0, "top3": 0, "emitted_any": 0, "reachable": 0, "unreachable_ids": [], "samples": []})
            rec["n"] += 1
            preds, lat_n = predict_next_words_onnx(sess, tok, c["context"], limit=3)
            if lat_n > 0:
                score_lats.append(lat_n)
            pred_words = [w for w, _ in preds]
            targets_lower = {t.lower() for t in c["acceptable_targets"]}
            if possible_words & targets_lower:
                rec["reachable"] += 1
            else:
                rec["unreachable_ids"].append(c["id"])
            if pred_words:
                rec["emitted_any"] += 1
                if pred_words[0].lower() in targets_lower:
                    rec["top1"] += 1
                if any(w.lower() in targets_lower for w in pred_words[:3]):
                    rec["top3"] += 1
            if len(rec["samples"]) < 5:
                rec["samples"].append({"ctx": c["context"], "preds": pred_words, "targets": c["acceptable_targets"][:4]})

    def summarize_map(src: dict[str, dict], include_failures: bool) -> dict:
        out = {}
        for cat, r in sorted(src.items()):
            n = max(1, r["n"])
            mean_d = round(sum(r["deltas"]) / max(1, len(r["deltas"])), 3) if r["deltas"] else None
            mean_bd = round(sum(r["deltas_boundary"]) / max(1, len(r["deltas_boundary"])), 3) if r["deltas_boundary"] else None
            if r["should_change"]:
                item = {
                    "n": r["n"],
                    "scored": r["scored"],
                    "rerank_top1": round(r["gold_top1"] / n, 4),
                    "rerank_top1_boundary": round(r["gold_top1_boundary"] / n, 4),
                    "lm_prefers_gold": round(r["lm_prefers_gold"] / n, 4),
                    "lm_prefers_gold_boundary": round(r["lm_prefers_gold_boundary"] / n, 4),
                    "delta_ge_1_8": round(r["delta_ge_1_8"] / n, 4),
                    "delta_ge_1_8_boundary": round(r["delta_ge_1_8_boundary"] / n, 4),
                    "mean_lm_delta": mean_d,
                    "mean_lm_delta_boundary": mean_bd,
                }
            else:
                item = {
                    "n": r["n"],
                    "scored": r["scored"],
                    "unchanged_preferred": round(r["unchanged_preferred"] / n, 4),
                    "unchanged_preferred_boundary": round(r["unchanged_preferred_boundary"] / n, 4),
                    "no_false_autoreplace": round(r["no_false_autoreplace"] / n, 4),
                    "no_false_autoreplace_boundary": round(r["no_false_autoreplace_boundary"] / n, 4),
                    "mean_margin_for_typed": mean_d,
                    "mean_margin_for_typed_boundary": mean_bd,
                }
            if include_failures:
                item["sample_failures"] = r["failures"][:5]
            out[cat] = item
        return out

    summary_rerank = summarize_map(rerank_stats, include_failures=True)
    summary_by_etype = summarize_map(etype_stats, include_failures=False)

    summary_nw = {}
    for cat, r in sorted(nw_stats.items()):
        n = max(1, r["n"])
        summary_nw[cat] = {
            "n": r["n"],
            "top1": round(r["top1"] / n, 4),
            "top3": round(r["top3"] / n, 4),
            "coverage": round(r["emitted_any"] / n, 4),
            "reachable_cases": r["reachable"], "unreachable_ids": r["unreachable_ids"],
            "samples": r["samples"][:4],
        }

    score_lats.sort()
    return {
        "rerank": summary_rerank,
        "by_error_type": summary_by_etype,
        "next_word": summary_nw,
        "latency": {
            "single_pass_p50_ms": round(statistics.median(score_lats), 2) if score_lats else None,
            "single_pass_p95_ms": round(score_lats[min(len(score_lats) - 1, int(0.95 * len(score_lats)))], 2) if score_lats else None,
            "rerank_by_inference_count": {
                str(count): {"n": len(times), "p50_ms": round(statistics.median(times), 2),
                             "p95_ms": round(float(np.percentile(times, 95)), 2)}
                for count, times in sorted(rerank_times.items())
            },
        },
    }


def verified_exclusions(meta: dict, heldout_paths: list[Path]) -> bool:
    training = meta.get("training", {})
    if "languages" not in training or training.get("exclusion_version") != 2:
        # The earlier author split assigns prolific contributors to training.
        return False
    from sanitize_and_export_onnx import sha256_file

    excluded = set(training.get("eval_exclusions", []))
    if not all(sha256_file(p) in excluded for p in [REG_PATH, *heldout_paths]):
        raise ValueError("Evaluation files differ from recorded training exclusions")
    return True


def evaluate_model_files(
    name: str,
    onnx_path: Path,
    tok_path: Path,
    languages: list[str],
    eval_dir: Path | None = None,
) -> dict:
    from sanitize_and_export_onnx import sha256_file, verify_onnx_contract

    proc = psutil.Process(os.getpid())
    rss_before = proc.memory_info().rss

    tok = KotlinParityTokenizer(tok_path)
    contract = verify_onnx_contract(onnx_path, expected_vocab=tok.vocab_size)
    hashes = {"onnxSha256": contract["sha256"], "tokenizerSha256": sha256_file(tok_path)}
    manifest = onnx_path.parent / "model_meta.json"
    if manifest.is_file():
        meta = json.loads(manifest.read_bytes())
        if meta["languages"] != languages or any(meta.get(k) != v for k, v in hashes.items()):
            raise ValueError("Check model, tokenizer and language IDs against model_meta.json")
    else:
        raise ValueError("Place model_meta.json next to the exported ONNX model")

    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 2
    opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    t0 = time.perf_counter()
    sess = ort.InferenceSession(str(onnx_path), sess_options=opts, providers=["CPUExecutionProvider"])
    load_ms = (time.perf_counter() - t0) * 1000.0
    # Warmup
    _ = sess.run(["logits"], {"input_ids": np.array([[10, 20, 30, 40]], dtype=np.int64)})
    rss_after = proc.memory_info().rss

    heldout_paths = [] if eval_dir is None else [
        eval_dir / f"tatoeba_heldout_{lang}_en.jsonl" for lang in languages if lang != "en"
    ]
    verified = verified_exclusions(meta, heldout_paths)
    ppl = eval_heldout_ppl(sess, tok, heldout_paths, max_docs_per_stratum=120)
    if eval_dir is not None:
        required = {f"tatoeba_{lang}_general" for lang in languages}
        if "de" in languages:
            required.add("tatoeba_de_long_compounds")
        if "fr" in languages:
            required.add("tatoeba_fr_accents_apostrophes")
        if missing := required - ppl.keys():
            raise ValueError(f"Missing held-out groups: {sorted(missing)}")
    reg = eval_regression_suite(sess, tok, languages)

    del sess
    return {
        "name": name,
        "languages": languages,
        **hashes,
        "regression_sha256": sha256_file(REG_PATH),
        "heldout_sha256": {p.name: sha256_file(p) for p in heldout_paths},
        "runtime": {"onnxruntime": ort.__version__, "tokenizers": tokenizers.__version__, "numpy": np.__version__},
        "onnx_bytes": onnx_path.stat().st_size,
        "onnx_mib": round(onnx_path.stat().st_size / (1024 * 1024), 2),
        "load_ms": round(load_ms, 2),
        "rss_delta_mib": round((rss_after - rss_before) / (1024 * 1024), 2),
        "contract_valid": contract["all_seq_shapes_valid"],
        "leak_count": contract["leak_count"],
        "output_decl": contract["outputs"][0]["dims"],
        "evaluation_split": "excluded_from_training" if verified else "possible_training_overlap",
        "heldout_ppl": ppl if verified else {},
        "comparison_ppl": {} if verified else ppl,
        "regression": reg,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--onnx", type=Path, required=True)
    parser.add_argument("--tokenizer", type=Path, required=True)
    parser.add_argument("--languages", required=True, help="For example de,en")
    parser.add_argument("--eval-dir", type=Path, help="Additional held-out files from build_heldout.py")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    languages = args.languages.split(",")
    result = evaluate_model_files("_".join(languages), args.onnx, args.tokenizer, languages, args.eval_dir)
    if not result["contract_valid"] or result["leak_count"] or not result["regression"]["rerank"]:
        raise ValueError("Failed model contract, export paths or missing evaluation cases")
    if any(v["failed_docs"] or v["bpc"] is None for v in (result["heldout_ppl"] or result["comparison_ppl"]).values()):
        raise ValueError("Unable to score held-out texts")
    if any(v["n"] != v["scored"] for v in result["regression"]["rerank"].values()):
        raise ValueError("Missing or failed candidate scores")
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(result, indent=2, ensure_ascii=False, allow_nan=False) + "\n", encoding="utf-8")
    print(args.out.name, result["regression"]["latency"])


if __name__ == "__main__":
    main()
