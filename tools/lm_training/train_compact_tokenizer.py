#!/usr/bin/env python3
"""Train a compact 8,192-vocab byte-level BPE tokenizer strictly on train.jsonl (zero eval leakage)."""

from __future__ import annotations

import argparse
import hashlib
import json
from datetime import datetime, timezone
from pathlib import Path
from tokenizers import Tokenizer, decoders, models, pre_tokenizers, trainers
from transformers import PreTrainedTokenizerFast


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def iter_train_texts(jsonl_path: Path, counter: dict[str, int] | None = None):
    with jsonl_path.open("r", encoding="utf-8") as f:
        for line in f:
            if not line.strip():
                continue
            row = json.loads(line)
            if row.get("split") != "train":
                raise RuntimeError(f"REFUSED non-train split in tokenizer training: {row.get('split')}")
            if counter is not None:
                counter["num_train_docs"] += 1
            yield row["text"]


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--train-jsonl", type=Path, required=True)
    parser.add_argument("--manifest-json", type=Path, default=None)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--vocab-size", type=int, default=8192)
    args = parser.parse_args()

    args.out_dir.mkdir(parents=True, exist_ok=True)
    min_frequency = 2
    special_tokens = ["<|eos|>", "<|pad|>", "<|unk|>"]
    tok = Tokenizer(models.BPE())
    tok.pre_tokenizer = pre_tokenizers.ByteLevel(add_prefix_space=False)
    tok.decoder = decoders.ByteLevel()

    trainer = trainers.BpeTrainer(
        vocab_size=args.vocab_size,
        min_frequency=min_frequency,
        special_tokens=special_tokens,
        initial_alphabet=pre_tokenizers.ByteLevel.alphabet(),
    )
    counter = {"num_train_docs": 0}
    tok.train_from_iterator(iter_train_texts(args.train_jsonl, counter), trainer=trainer)

    hf_tok = PreTrainedTokenizerFast(
        tokenizer_object=tok,
        eos_token="<|eos|>",
        bos_token="<|eos|>",
        pad_token="<|pad|>",
        unk_token="<|unk|>",
    )
    hf_tok.save_pretrained(args.out_dir)

    tokenizer_json_path = args.out_dir / "tokenizer.json"
    provenance = {
        "train_jsonl": str(args.train_jsonl.resolve()),
        "train_jsonl_sha256": sha256_file(args.train_jsonl),
        "manifest_json": str(args.manifest_json.resolve()) if args.manifest_json is not None else None,
        "manifest_sha256": sha256_file(args.manifest_json) if args.manifest_json is not None else None,
        "vocab_size": len(hf_tok),
        "requested_vocab_size": args.vocab_size,
        "min_frequency": min_frequency,
        "special_tokens": special_tokens,
        "num_train_docs": counter["num_train_docs"],
        "tokenizer_json_sha256": sha256_file(tokenizer_json_path),
        "timestamp_utc": datetime.now(timezone.utc).isoformat(),
    }
    (args.out_dir / "tokenizer_provenance.json").write_text(
        json.dumps(provenance, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )

    # Quick sanity check on German umlauts & English
    for sample in ["Ich möchte morgen früh einkaufen gehen.", "Übergrößengeschäft öffnen wir frühestens.", "I would like coffee please."]:
        ids = hf_tok.encode(sample, add_special_tokens=False)
        decoded = hf_tok.decode(ids)
        assert decoded == sample, f"Roundtrip mismatch: {sample!r} != {decoded!r}"
        print(f"OK ({len(ids)} tok): {sample} -> {hf_tok.convert_ids_to_tokens(ids)[:10]}")


if __name__ == "__main__":
    main()
