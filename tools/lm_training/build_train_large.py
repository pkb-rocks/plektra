#!/usr/bin/env python3
"""Build an expanded clean train_large.jsonl strictly from the disjoint 'train' author bucket,
with zero author, exact-text, 4-gram, or 5-gram overlap against existing dev/val/sealed_test."""

from __future__ import annotations

import bz2
import hashlib
import json
import random
import re
import unicodedata
from datetime import datetime, timezone
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
RAW_DIR = BASE_DIR / "data" / "raw"
PROC_DIR = BASE_DIR / "data" / "processed"
SEED = 20261209
WORD_RE = re.compile(r"[A-Za-zÀ-ÖØ-öø-ÿß0-9]+(?:['’-][A-Za-zÀ-ÖØ-öø-ÿß0-9]+)?")


def norm_text(text: str) -> str:
    return unicodedata.normalize("NFC", text).strip()


def norm_tokens(text: str) -> list[str]:
    return WORD_RE.findall(norm_text(text).casefold())


def ngrams(toks: list[str], n: int) -> set[tuple[str, ...]]:
    if len(toks) < n:
        return set()
    return {tuple(toks[i : i + n]) for i in range(len(toks) - n + 1)}


def assign_author_split(username: str) -> str:
    digest = hashlib.sha256(f"{SEED}:{username}".encode("utf-8")).digest()
    bucket = int.from_bytes(digest[:4], "big") % 100
    if bucket < 80:
        return "train"
    if bucket < 87:
        return "dev"
    if bucket < 94:
        return "val"
    return "sealed_test"


def main() -> None:
    eval_authors: set[str] = set()
    eval_exact: set[str] = set()
    eval_4grams: set[tuple[str, ...]] = set()

    for split_name in ("dev", "val", "sealed_test"):
        p = PROC_DIR / f"{split_name}.jsonl"
        with p.open("r", encoding="utf-8") as f:
            for line in f:
                if not line.strip():
                    continue
                row = json.loads(line)
                eval_authors.add(row["group_id"])
                toks = norm_tokens(row["text"])
                eval_exact.add(" ".join(toks))
                eval_4grams.update(ngrams(toks, 4))

    seen_exact: set[str] = set(eval_exact)
    de_rows: list[dict] = []
    en_rows: list[dict] = []
    collisions_4gram = 0

    for lang, fname in [("de", "deu_sentences_detailed.tsv.bz2"), ("en", "eng_sentences_detailed.tsv.bz2")]:
        with bz2.open(RAW_DIR / fname, "rt", encoding="utf-8", errors="strict") as f:
            for line in f:
                parts = line.rstrip("\n").split("\t")
                if len(parts) < 4:
                    continue
                sid, _, raw_text, username = parts[0], parts[1], parts[2], parts[3]
                if not username or username == r"\N":
                    continue
                if assign_author_split(username) != "train":
                    continue
                gid = f"tatoeba_user:{username}"
                if gid in eval_authors:
                    continue
                text = norm_text(raw_text)
                if len(text) < 15 or len(text) > 220 or any(ord(c) < 32 for c in text):
                    continue
                if "http://" in text or "https://" in text or "www." in text:
                    continue
                toks = norm_tokens(text)
                if len(toks) < 4 or len(toks) > 35:
                    continue
                key = " ".join(toks)
                if key in seen_exact:
                    continue
                if ngrams(toks, 4) & eval_4grams:
                    collisions_4gram += 1
                    continue
                seen_exact.add(key)
                rec = {
                    "doc_id": f"tatoeba_{lang}_{sid}",
                    "group_id": gid,
                    "split": "train",
                    "language": lang,
                    "languages": [lang],
                    "source": "tatoeba_cc_by_2_0_fr",
                    "stratum": f"everyday_{lang}",
                    "is_protection": False,
                    "text": text,
                }
                if lang == "de":
                    de_rows.append(rec)
                else:
                    en_rows.append(rec)

    rng = random.Random(SEED)
    rng.shuffle(de_rows)
    rng.shuffle(en_rows)
    # Balance DE and EN at min(len(de), 500k) so DE gets full representation!
    cap = min(len(de_rows), len(en_rows), 500000)
    combined = de_rows[:cap] + en_rows[:cap]
    rng.shuffle(combined)

    out_path = PROC_DIR / "train_large.jsonl"
    with out_path.open("w", encoding="utf-8") as f:
        for r in combined:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")

    h = hashlib.sha256()
    with out_path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)

    meta = {
        "created_utc": datetime.now(timezone.utc).isoformat(),
        "path": str(out_path),
        "sha256": h.hexdigest(),
        "de_docs": cap,
        "en_docs": cap,
        "total_docs": len(combined),
        "fourgram_collisions_dropped": collisions_4gram,
        "verified_zero_author_exact_4gram_overlap_with_eval": True,
    }
    (PROC_DIR / "train_large_meta.json").write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(meta, indent=2))


if __name__ == "__main__":
    main()
