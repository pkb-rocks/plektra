#!/usr/bin/env python3
"""Score all single-token next-word prompts against one extracted language pack."""

import argparse
import hashlib
import json
from pathlib import Path

import onnxruntime as ort
from evaluate_lm import (
    CLEAN_WORD_RE,
    REG_PATH,
    KotlinParityTokenizer,
    predict_next_words_onnx,
)

SUPPLEMENT = REG_PATH.with_name("additional_next_word_cases.jsonl")


def score(directory: Path) -> dict:
    meta = json.loads((directory / "model_meta.json").read_bytes())
    for name in ("onnx", "tokenizer"):
        path = directory / {"onnx": "model_stateless_int8.onnx", "tokenizer": "tokenizer.json"}[name]
        if hashlib.sha256(path.read_bytes()).hexdigest() != meta[name + "Sha256"]:
            raise ValueError(f"{name} does not match model_meta.json")
    tok = KotlinParityTokenizer(directory / "tokenizer.json")
    vocabulary = {s.strip().lower() for s in tok.id_to_decoded.values()
                  if s.startswith(" ") and len(s.strip()) >= 2 and CLEAN_WORD_RE.match(s.strip())}
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 2
    sess = ort.InferenceSession(str(directory / "model_stateless_int8.onnx"), sess_options=opts,
                                providers=["CPUExecutionProvider"])
    languages = set(meta["languages"])
    groups = {}
    inputs = {}
    rows = {}
    for file in (REG_PATH, SUPPLEMENT):
        data = file.read_bytes()
        inputs[file.name] = hashlib.sha256(data).hexdigest()
        for line in data.splitlines():
            case = json.loads(line)
            if case["task"] != "next_word" or not set(case["lang_profile"].split("_")) <= languages:
                continue
            if case["id"] in rows:
                raise ValueError(f"Duplicate ID {case['id']}")
            targets = {w.lower() for w in case["acceptable_targets"]}
            predictions, _ = predict_next_words_onnx(sess, tok, case["context"])
            words = [w for w, _ in predictions]
            rank = next((i for i, w in enumerate(words, 1) if w.lower() in targets), None)
            group = groups.setdefault(case["category"], dict(count=0, reachable=0, top1=0, top3=0))
            group["count"] += 1
            group["reachable"] += bool(targets & vocabulary)
            group["top1"] += rank == 1
            group["top3"] += rank is not None
            rows[case["id"]] = dict(context=case["context"], targets=sorted(targets),
                                    reachable=sorted(targets & vocabulary), predicted=words, rank=rank)
    if any(f"next_word_{lang}" not in groups for lang in languages):
        raise ValueError("Missing language-specific prompts")
    return dict(model=meta["onnxSha256"], tokenizer=meta["tokenizerSha256"], cases=inputs,
                runtime=ort.__version__, groups=groups, examples=rows)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    result = score(args.directory)
    args.out.write_text(json.dumps(result, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(args.directory.name, result["groups"])
