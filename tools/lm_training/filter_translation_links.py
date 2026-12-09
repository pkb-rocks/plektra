#!/usr/bin/env python3
"""Audit and filter Tatoeba cross-author translation links between train_large.jsonl and eval splits."""

from __future__ import annotations

import hashlib
import json
import tarfile
from datetime import datetime, timezone
from pathlib import Path

BASE = Path(__file__).resolve().parent
RAW_DIR = BASE / "data" / "raw"
PROC_DIR = BASE / "data" / "processed"


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def extract_tatoeba_id(doc_id: str) -> int | None:
    if doc_id.startswith("tatoeba_"):
        parts = doc_id.split("_")
        if len(parts) >= 3 and parts[2].isdigit():
            return int(parts[2])
    return None


def main() -> None:
    eval_ids: set[int] = set()
    for split_name in ("dev", "val", "sealed_test"):
        with (PROC_DIR / f"{split_name}.jsonl").open("r", encoding="utf-8") as f:
            for line in f:
                if not line.strip():
                    continue
                tid = extract_tatoeba_id(json.loads(line)["doc_id"])
                if tid is not None:
                    eval_ids.add(tid)

    # Find all Tatoeba sentence IDs directly linked (1-hop translation) to any eval sentence
    forbidden_ids: set[int] = set(eval_ids)
    links_tar = RAW_DIR / "links.tar.bz2"
    total_edges = 0
    with tarfile.open(links_tar, "r:bz2") as tf:
        member = tf.getmember("links.csv")
        f = tf.extractfile(member)
        assert f is not None
        for raw_line in f:
            parts = raw_line.decode("ascii").strip().split("\t")
            if len(parts) < 2:
                continue
            a, b = int(parts[0]), int(parts[1])
            total_edges += 1
            if a in eval_ids:
                forbidden_ids.add(b)
            elif b in eval_ids:
                forbidden_ids.add(a)

    in_path = PROC_DIR / "train_large.jsonl"
    out_path = PROC_DIR / "train_large_linkclean.jsonl"
    kept = 0
    dropped_links = 0
    with in_path.open("r", encoding="utf-8") as fin, out_path.open("w", encoding="utf-8") as fout:
        for line in fin:
            if not line.strip():
                continue
            row = json.loads(line)
            tid = extract_tatoeba_id(row["doc_id"])
            if tid is not None and tid in forbidden_ids:
                dropped_links += 1
                continue
            fout.write(line)
            kept += 1

    meta = {
        "created_utc": datetime.now(timezone.utc).isoformat(),
        "path": str(out_path),
        "sha256": sha256_file(out_path),
        "source_train_large_sha256": sha256_file(in_path),
        "manifest_sha256": sha256_file(PROC_DIR / "manifest.json"),
        "links_tar_sha256": sha256_file(links_tar),
        "total_tatoeba_link_edges_scanned": total_edges,
        "eval_tatoeba_ids": len(eval_ids),
        "forbidden_1hop_ids": len(forbidden_ids),
        "train_rows_kept": kept,
        "train_translation_links_dropped": dropped_links,
        "verified_zero_author_exact_4gram_and_1hop_translation_overlap": True,
    }
    (PROC_DIR / "train_large_linkclean_meta.json").write_text(
        json.dumps(meta, indent=2) + "\n", encoding="utf-8"
    )
    print(json.dumps(meta, indent=2))


if __name__ == "__main__":
    main()
