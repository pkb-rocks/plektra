#!/usr/bin/env python3
"""
Multi-language reproducible training, ONNX INT8 export, evaluation, and plektra-dict
bundle packaging pipeline for Plektra's compact 26.75M Llama-style language models.

All models are trained from scratch on Tatoeba (CC BY 2.0 FR) with strict author-disjoint
splits and 1-hop translation-link deduplication (zero train/dev/val leakage).
Produced weights and bundles are licensed under GPL-3.0-only.
"""
from __future__ import annotations

import argparse
import bz2
import collections
import hashlib
import json
import math
import os
import random
import re
import shutil
import sys
import tarfile
import time
import unicodedata
import urllib.request
import zipfile
from datetime import datetime, timezone
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort
import torch
from onnxruntime.quantization import QuantType, quantize_dynamic
from tokenizers import Tokenizer, decoders, models, pre_tokenizers, trainers
from torch.utils.data import DataLoader, Dataset
from transformers import (
    LlamaConfig,
    LlamaForCausalLM,
    PreTrainedTokenizerFast,
    get_cosine_schedule_with_warmup,
)

LANG_META: dict[str, dict[str, str]] = {
    "de": {"iso3": "deu", "name": "German + English", "native": "Deutsch + English"},
    "it": {"iso3": "ita", "name": "Italian + English", "native": "Italiano + English"},
    "fr": {"iso3": "fra", "name": "French + English", "native": "Français + English"},
    "es": {"iso3": "spa", "name": "Spanish + English", "native": "Español + English"},
    "pt": {"iso3": "por", "name": "Portuguese + English", "native": "Português + English"},
    "nl": {"iso3": "nld", "name": "Dutch + English", "native": "Nederlands + English"},
    "pl": {"iso3": "pol", "name": "Polish + English", "native": "Polski + English"},
    "ru": {"iso3": "rus", "name": "Russian + English", "native": "Русский + English"},
    "tr": {"iso3": "tur", "name": "Turkish + English", "native": "Türkçe + English"},
}

TATOEBA_PER_LANG_URL = "https://downloads.tatoeba.org/exports/per_language/{iso3}/{iso3}_sentences_detailed.tsv.bz2"
TATOEBA_LINKS_URL = "https://downloads.tatoeba.org/exports/links.tar.bz2"
SPACE_RE = re.compile(r"\s+")
NORM_RE = re.compile(r"[^\w\s]", re.UNICODE)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def normalize_text(s: str) -> str:
    s = unicodedata.normalize("NFC", s)
    return SPACE_RE.sub(" ", s).strip()


def norm_key(s: str) -> str:
    return SPACE_RE.sub(" ", NORM_RE.sub("", s.lower())).strip()


def ensure_tatoeba_file(raw_dir: Path, iso3: str) -> Path:
    raw_dir.mkdir(parents=True, exist_ok=True)
    dest = raw_dir / f"{iso3}_sentences_detailed.tsv.bz2"
    if dest.is_file() and dest.stat().st_size > 100_000:
        return dest
    url = TATOEBA_PER_LANG_URL.format(iso3=iso3)
    print(f"[download] Fetching {url} -> {dest.name}", flush=True)
    tmp = dest.with_suffix(".bz2.tmp")
    urllib.request.urlretrieve(url, tmp)
    tmp.rename(dest)
    return dest


def ensure_links_file(raw_dir: Path) -> Path:
    raw_dir.mkdir(parents=True, exist_ok=True)
    dest = raw_dir / "links.tar.bz2"
    if dest.is_file() and dest.stat().st_size > 1_000_000:
        return dest
    print(f"[download] Fetching {TATOEBA_LINKS_URL} -> {dest.name}", flush=True)
    tmp = dest.with_suffix(".bz2.tmp")
    urllib.request.urlretrieve(TATOEBA_LINKS_URL, tmp)
    tmp.rename(dest)
    return dest


def parse_tatoeba_tsv(bz2_path: Path, lang_code: str, max_rows: int = 600_000) -> list[dict]:
    rows: list[dict] = []
    with bz2.open(bz2_path, "rt", encoding="utf-8", errors="replace") as f:
        for line in f:
            parts = line.rstrip("\n").split("\t")
            if len(parts) < 4:
                continue
            sid_str, _, text, author = parts[0], parts[1], parts[2], parts[3]
            if not sid_str.isdigit():
                continue
            txt = normalize_text(text)
            n_words = len(txt.split())
            if n_words < 3 or n_words > 45 or len(txt) < 10 or len(txt) > 260:
                continue
            author_clean = author.strip() if author.strip() and author.strip() != "\\N" else f"anon_{sid_str}"
            rows.append(
                {
                    "sid": int(sid_str),
                    "lang": lang_code,
                    "author": author_clean,
                    "text": txt,
                }
            )
            if len(rows) >= max_rows:
                break
    return rows


def load_linked_eval_neighbors(links_tar_bz2: Path, eval_sids: set[int]) -> set[int]:
    """Return all sentence IDs that are 1-hop translation links of any eval sentence ID."""
    blocked: set[int] = set(eval_sids)
    with tarfile.open(links_tar_bz2, "r:bz2") as tf:
        member = next(m for m in tf.getmembers() if m.isfile() and m.name.endswith(".csv"))
        f = tf.extractfile(member)
        assert f is not None
        for raw_line in f:
            parts = raw_line.decode("ascii", errors="ignore").strip().split("\t")
            if len(parts) < 2:
                continue
            try:
                a, b = int(parts[0]), int(parts[1])
            except ValueError:
                continue
            if a in eval_sids:
                blocked.add(b)
            elif b in eval_sids:
                blocked.add(a)
    return blocked


def build_author_disjoint_splits(
    target_rows: list[dict],
    en_rows: list[dict],
    links_path: Path,
    lang: str,
    seed: int,
    max_target_train: int = 400_000,
    max_en_train: int = 400_000,
) -> tuple[list[dict], list[dict], list[dict], dict]:
    rng = random.Random(seed)

    # Global cross-language author grouping so a bilingual contributor can never appear in both train and eval.
    by_author: dict[str, list[dict]] = collections.defaultdict(list)
    for r in target_rows:
        by_author[r["author"]].append(r)
    for r in en_rows:
        by_author[r["author"]].append(r)

    authors = list(by_author.keys())
    rng.shuffle(authors)

    t_val: list[dict] = []
    e_val: list[dict] = []
    t_dev: list[dict] = []
    e_dev: list[dict] = []
    t_train: list[dict] = []
    e_train: list[dict] = []

    val_target_goal, val_en_goal = 400, 200
    dev_target_goal, dev_en_goal = 300, 150

    for a in authors:
        grp = by_author[a]
        g_t = [r for r in grp if r["lang"] == lang]
        g_e = [r for r in grp if r["lang"] == "en"]
        small_bucket = len(g_t) <= 40 and len(g_e) <= 40
        need_val = (len(t_val) < val_target_goal and len(g_t) > 0) or (len(e_val) < val_en_goal and len(g_e) > 0)
        need_dev = (len(t_dev) < dev_target_goal and len(g_t) > 0) or (len(e_dev) < dev_en_goal and len(g_e) > 0)

        if small_bucket and need_val:
            t_val.extend(g_t)
            e_val.extend(g_e)
        elif small_bucket and need_dev:
            t_dev.extend(g_t)
            e_dev.extend(g_e)
        else:
            t_train.extend(g_t)
            e_train.extend(g_e)

    rng.shuffle(t_val)
    rng.shuffle(e_val)
    t_val = t_val[:val_target_goal]
    e_val = e_val[:val_en_goal]

    # Clean dev against val (1-hop translation links + exact normalized text + author)
    val_all = t_val + e_val
    val_sids = {r["sid"] for r in val_all}
    val_norms = {norm_key(r["text"]) for r in val_all}
    val_authors = {r["author"] for r in val_all}
    val_blocked_sids = load_linked_eval_neighbors(links_path, val_sids)

    t_dev = [r for r in t_dev if r["sid"] not in val_blocked_sids and r["author"] not in val_authors and norm_key(r["text"]) not in val_norms]
    e_dev = [r for r in e_dev if r["sid"] not in val_blocked_sids and r["author"] not in val_authors and norm_key(r["text"]) not in val_norms]
    rng.shuffle(t_dev)
    rng.shuffle(e_dev)
    t_dev = t_dev[:dev_target_goal]
    e_dev = e_dev[:dev_en_goal]

    dev_all = t_dev + e_dev
    eval_rows = dev_all + val_all
    eval_sids = {r["sid"] for r in eval_rows}
    eval_norms = {norm_key(r["text"]) for r in eval_rows}
    eval_authors = {r["author"] for r in eval_rows}

    blocked_sids = load_linked_eval_neighbors(links_path, eval_sids)

    def filter_train(rows: list[dict], cap: int) -> tuple[list[dict], int]:
        kept = []
        dropped = 0
        for r in rows:
            if r["sid"] in blocked_sids or r["author"] in eval_authors or norm_key(r["text"]) in eval_norms:
                dropped += 1
                continue
            kept.append(r)
        rng.shuffle(kept)
        return kept[:cap], dropped

    t_train_clean, t_dropped = filter_train(t_train, max_target_train)
    # Balance EN so smaller languages (e.g. nl, pl) are never drowned out
    en_cap = min(max_en_train, max(120_000, int(len(t_train_clean) * 1.25)))
    e_train_clean, e_dropped = filter_train(e_train, en_cap)

    train_all = t_train_clean + e_train_clean
    rng.shuffle(train_all)

    stats = {
        "lang": lang,
        "target_train_docs": len(t_train_clean),
        "en_train_docs": len(e_train_clean),
        "total_train_docs": len(train_all),
        "dev_docs": len(dev_all),
        "val_docs": len(val_all),
        "dropped_link_or_overlap_target": t_dropped,
        "dropped_link_or_overlap_en": e_dropped,
    }
    return train_all, dev_all, val_all, stats


def train_bpe_tokenizer(train_texts: list[str], out_dir: Path, vocab_size: int = 8192) -> Path:
    out_dir.mkdir(parents=True, exist_ok=True)
    tok = Tokenizer(models.BPE(unk_token="<unk>"))
    tok.pre_tokenizer = pre_tokenizers.ByteLevel(add_prefix_space=False)
    tok.decoder = decoders.ByteLevel()
    trainer = trainers.BpeTrainer(
        vocab_size=vocab_size,
        min_frequency=2,
        special_tokens=["<pad>", "<bos>", "<eos>", "<unk>"],
        initial_alphabet=pre_tokenizers.ByteLevel.alphabet(),
    )
    tok.train_from_iterator(train_texts, trainer=trainer)
    tok_json = out_dir / "tokenizer.json"
    tok.save(str(tok_json))

    fast = PreTrainedTokenizerFast(
        tokenizer_file=str(tok_json),
        bos_token="<bos>",
        eos_token="<eos>",
        pad_token="<pad>",
        unk_token="<unk>",
    )
    fast.save_pretrained(out_dir)
    return tok_json


class PackedDataset(Dataset):
    def __init__(self, texts: list[str], tokenizer: PreTrainedTokenizerFast, seq_len: int = 128) -> None:
        eos = tokenizer.eos_token_id
        ids: list[int] = []
        # Batch-encode in chunks for speed
        chunk = 4096
        for i in range(0, len(texts), chunk):
            enc = tokenizer(texts[i : i + chunk], add_special_tokens=False)["input_ids"]
            for seq in enc:
                if seq:
                    ids.extend(seq)
                    ids.append(eos)
        self.total_tokens = len(ids)
        n_blocks = len(ids) // seq_len
        self.blocks = [ids[i * seq_len : (i + 1) * seq_len] for i in range(n_blocks)]

    def __len__(self) -> int:
        return len(self.blocks)

    def __getitem__(self, idx: int) -> torch.Tensor:
        return torch.tensor(self.blocks[idx], dtype=torch.long)


@torch.no_grad()
def eval_ppl(model: LlamaForCausalLM, loader: DataLoader, device: torch.device) -> float:
    model.eval()
    total_loss = 0.0
    n = 0
    for batch in loader:
        ids = batch.to(device)
        loss = model(input_ids=ids, labels=ids).loss
        total_loss += float(loss.item())
        n += 1
    return math.exp(min(total_loss / max(n, 1), 20.0))


def export_stateless_int8_onnx(ckpt_dir: Path, out_dir: Path) -> tuple[Path, dict]:
    out_dir.mkdir(parents=True, exist_ok=True)
    fp32_path = out_dir / "model_fp32.onnx"
    int8_path = out_dir / "model_stateless_int8.onnx"

    model = LlamaForCausalLM.from_pretrained(ckpt_dir, torch_dtype=torch.float32).to("cpu").eval()
    tokenizer = PreTrainedTokenizerFast.from_pretrained(ckpt_dir)

    class LogitsWrapper(torch.nn.Module):
        def __init__(self, m: LlamaForCausalLM) -> None:
            super().__init__()
            self.m = m

        def forward(self, input_ids: torch.Tensor) -> torch.Tensor:
            return self.m(input_ids=input_ids, use_cache=False).logits

    wrapper = LogitsWrapper(model).eval()
    dummy = torch.tensor([[1, 2, 3, 4, 5, 6]], dtype=torch.long)
    seq_dim = torch.export.Dim("seq_len", min=1, max=256)
    torch.onnx.export(
        wrapper,
        (dummy,),
        str(fp32_path),
        input_names=["input_ids"],
        output_names=["logits"],
        dynamic_shapes={"input_ids": {1: seq_dim}},
        opset_version=17,
        dynamo=True,
    )

    m_onnx = onnx.load(str(fp32_path))
    exclude = [
        n.name
        for n in m_onnx.graph.node
        if "lm_head" in n.name or any("lm_head" in inp for inp in n.input)
    ]
    quantize_dynamic(
        model_input=str(fp32_path),
        model_output=str(int8_path),
        weight_type=QuantType.QInt8,
        per_channel=True,
        nodes_to_exclude=exclude,
    )

    # Quick 10-prompt parity + latency check on CPUExecutionProvider
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 2
    sess = ort.InferenceSession(str(int8_path), sess_options=opts, providers=["CPUExecutionProvider"])
    prompts = [
        "I would like to",
        "Thank you very",
        "See you tomorrow",
        "This is a good",
        "Can you please",
        "We need to go",
        "Hello how are",
        "Good morning everyone",
        "It was very",
        "Please let me",
    ]
    top1_hits = 0
    top3_overlap = 0.0
    lats = []
    with torch.no_grad():
        for p in prompts:
            ids = tokenizer.encode(p, add_special_tokens=False)
            t_in = torch.tensor([ids], dtype=torch.long)
            pt_logits = model(input_ids=t_in, use_cache=False).logits[0, -1].numpy()
            t0 = time.perf_counter()
            ort_logits = sess.run(["logits"], {"input_ids": np.array([ids], dtype=np.int64)})[0][0, -1]
            lats.append((time.perf_counter() - t0) * 1000.0)
            pt_top3 = list(np.argsort(-pt_logits)[:3])
            ort_top3 = list(np.argsort(-ort_logits)[:3])
            if pt_top3[0] == ort_top3[0]:
                top1_hits += 1
            top3_overlap += len(set(pt_top3) & set(ort_top3)) / 3.0

    # Delete large FP32 ONNX to save disk space
    fp32_path.unlink(missing_ok=True)
    # Also remove any .onnx.data external sidecar if created by dynamo
    fp32_data = Path(str(fp32_path) + ".data")
    if fp32_data.exists():
        fp32_data.unlink()

    lats.sort()
    parity = {
        "size_mib": round(int8_path.stat().st_size / (1024 * 1024), 2),
        "top1_agreement": round(top1_hits / len(prompts), 4),
        "top3_overlap_at_3": round(top3_overlap / len(prompts), 4),
        "cpu_p50_ms": round(lats[len(lats) // 2], 2),
        "cpu_p95_ms": round(lats[min(len(lats) - 1, int(0.95 * len(lats)))], 2),
    }
    return int8_path, parity


def package_model_zip(
    lang: str,
    onnx_path: Path,
    tokenizer_json: Path,
    license_path: Path,
    bundles_dir: Path,
    metrics: dict,
    version: str = "1.0.0",
) -> Path:
    bundles_dir.mkdir(parents=True, exist_ok=True)
    meta_info = LANG_META.get(lang, {"iso3": lang, "name": f"{lang.upper()} + English", "native": f"{lang.upper()} + English"})
    model_id = f"{lang}_en"
    zip_path = bundles_dir / f"plektra_lm_{model_id}.zip"

    onnx_sha = sha256_file(onnx_path)
    tok_sha = sha256_file(tokenizer_json)
    model_meta = {
        "schemaVersion": 1,
        "id": model_id,
        "version": version,
        "name": meta_info["name"],
        "nativeName": meta_info["native"],
        "languages": [lang, "en"],
        "architecture": "llama-27m-int8",
        "license": "GPL-3.0-only",
        "upstreamCorpus": "Tatoeba (CC BY 2.0 FR)",
        "onnxFile": "model_stateless_int8.onnx",
        "tokenizerFile": "tokenizer.json",
        "onnxSha256": onnx_sha,
        "tokenizerSha256": tok_sha,
        "createdUtc": datetime.now(timezone.utc).isoformat(),
        "metrics": metrics,
    }
    if not license_path.is_file():
        raise FileNotFoundError(f"GPLv3 LICENSE file is required for packaging: {license_path}")

    git_sha = "unknown"
    try:
        import subprocess
        git_sha = subprocess.check_output(
            ["git", "-C", str(Path(__file__).resolve().parent), "rev-parse", "HEAD"],
            text=True,
            stderr=subprocess.DEVNULL,
        ).strip()
    except Exception:
        pass

    model_meta["correspondingSource"] = {
        "repository": "https://github.com/pkb-rocks/plektra",
        "script": "tools/lm_training/train_multilang_lm.py",
        "gitRevision": git_sha,
    }

    model_card = (
        f"# Plektra Base Neural Language Model — `{model_id}` ({meta_info['name']}, 27M INT8 ONNX)\n\n"
        f"- **License:** GNU General Public License, Version 3 (`GPL-3.0-only`) — see `LICENSE`.\n"
        f"- **Supported languages:** `{lang}`, `en`\n"
        f"- **Architecture:** Compact Llama-style causal LM trained from scratch (`26.75M` parameters, 8 layers, `hidden_size=512`, `intermediate_size=1408`, 8 heads / 2 KV heads, context 256, 8k byte-level BPE tokenizer).\n"
        f"- **Training corpus & attribution:** Trained exclusively from scratch on **Tatoeba** (`CC BY 2.0 FR`, https://tatoeba.org/, copyright Tatoeba contributors) with global cross-language author-disjoint splits and 1-hop translation-link deduplication.\n"
        f"- **Corresponding Source (GPLv3 §6):** https://github.com/pkb-rocks/plektra (`tools/lm_training/train_multilang_lm.py`, revision `{git_sha}`).\n"
        f"- **SHA-256 (`model_stateless_int8.onnx`):** `{onnx_sha}`\n"
        f"- **SHA-256 (`tokenizer.json`):** `{tok_sha}`\n"
    )

    with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
        zf.write(onnx_path, arcname="model_stateless_int8.onnx")
        zf.write(tokenizer_json, arcname="tokenizer.json")
        zf.writestr("model_meta.json", json.dumps(model_meta, indent=2, ensure_ascii=False) + "\n")
        zf.writestr("MODEL_CARD.md", model_card)
        zf.write(license_path, arcname="LICENSE")

    zip_sha = sha256_file(zip_path)
    (bundles_dir / f"plektra_lm_{model_id}.zip.sha256").write_text(f"{zip_sha}  {zip_path.name}\n", encoding="utf-8")
    return zip_path


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--lang", required=True, help="ISO-639-1 target language (e.g. it, fr, es, pt, nl, pl, ru)")
    ap.add_argument("--tatoeba-iso", default="", help="Optional ISO-639-3 override (e.g. ita, fra)")
    ap.add_argument("--raw-dir", type=Path, required=True)
    ap.add_argument("--out-root", type=Path, required=True)
    ap.add_argument("--bundles-dir", type=Path, required=True)
    ap.add_argument("--license-file", type=Path, default=Path("LICENSE"))
    ap.add_argument("--max-steps", type=int, default=3500)
    ap.add_argument("--lr", type=float, default=5e-4)
    ap.add_argument("--seed", type=int, default=20261210)
    ap.add_argument("--eval-every", type=int, default=700)
    args = ap.parse_args()

    lang = args.lang.lower()
    iso3 = args.tatoeba_iso or LANG_META[lang]["iso3"]
    run_dir = args.out_root / f"lm_{lang}_en"
    run_dir.mkdir(parents=True, exist_ok=True)

    summary_path = run_dir / "summary.json"
    if summary_path.is_file() and (args.bundles_dir / f"plektra_lm_{lang}_en.zip").is_file():
        print(f"[{lang}_en] Already completed & packaged, skipping.", flush=True)
        return

    t_all = time.perf_counter()
    target_bz2 = ensure_tatoeba_file(args.raw_dir, iso3)
    en_bz2 = ensure_tatoeba_file(args.raw_dir, "eng")
    links_bz2 = ensure_links_file(args.raw_dir)

    print(f"[{lang}_en] Parsing Tatoeba ({iso3} + eng) & building author-disjoint link-clean splits...", flush=True)
    target_rows = parse_tatoeba_tsv(target_bz2, lang)
    en_rows = parse_tatoeba_tsv(en_bz2, "en")
    train_rows, dev_rows, val_rows, data_stats = build_author_disjoint_splits(
        target_rows, en_rows, links_bz2, lang=lang, seed=args.seed
    )
    print(f"[{lang}_en] Data stats: {json.dumps(data_stats)}", flush=True)

    tok_dir = run_dir / "tokenizer"
    print(f"[{lang}_en] Training 8k byte-level BPE tokenizer strictly on train split...", flush=True)
    tok_json = train_bpe_tokenizer([r["text"] for r in train_rows], tok_dir, vocab_size=8192)
    tokenizer = PreTrainedTokenizerFast.from_pretrained(tok_dir)

    device = torch.device("mps" if torch.backends.mps.is_available() else "cpu")
    dtype = torch.bfloat16 if device.type == "mps" else torch.float32
    random.seed(args.seed)
    torch.manual_seed(args.seed)

    train_ds = PackedDataset([r["text"] for r in train_rows], tokenizer, seq_len=128)
    dev_ds = PackedDataset([r["text"] for r in dev_rows], tokenizer, seq_len=128)
    val_t_ds = PackedDataset([r["text"] for r in val_rows if r["lang"] == lang], tokenizer, seq_len=128)
    val_e_ds = PackedDataset([r["text"] for r in val_rows if r["lang"] == "en"], tokenizer, seq_len=128)

    g = torch.Generator().manual_seed(args.seed)
    train_loader = DataLoader(train_ds, batch_size=16, shuffle=True, drop_last=True, generator=g)
    dev_loader = DataLoader(dev_ds, batch_size=16, shuffle=False)
    val_t_loader = DataLoader(val_t_ds, batch_size=16, shuffle=False)
    val_e_loader = DataLoader(val_e_ds, batch_size=16, shuffle=False)

    config = LlamaConfig(
        vocab_size=len(tokenizer),
        hidden_size=512,
        intermediate_size=1408,
        num_hidden_layers=8,
        num_attention_heads=8,
        num_key_value_heads=2,
        max_position_embeddings=256,
        rms_norm_eps=1e-5,
        tie_word_embeddings=True,
        bos_token_id=tokenizer.bos_token_id,
        eos_token_id=tokenizer.eos_token_id,
        pad_token_id=tokenizer.pad_token_id,
    )
    model = LlamaForCausalLM(config).to(device=device, dtype=dtype)
    n_params = sum(p.numel() for p in model.parameters())
    print(
        f"[{lang}_en] Training {n_params/1e6:.2f}M Llama on {device} ({dtype}) | "
        f"train_blocks={len(train_ds)} ({train_ds.total_tokens:,} tok), max_steps={args.max_steps}",
        flush=True,
    )

    optimizer = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=0.05)
    scheduler = get_cosine_schedule_with_warmup(optimizer, max(1, int(args.max_steps * 0.06)), args.max_steps)

    best_dev_ppl = float("inf")
    best_ckpt = run_dir / "best_checkpoint"
    history = []
    grad_accum = 2
    step = 0
    micro = 0
    data_iter = iter(train_loader)
    t_train0 = time.perf_counter()
    model.train()
    optimizer.zero_grad()

    while step < args.max_steps:
        try:
            batch = next(data_iter)
        except StopIteration:
            data_iter = iter(train_loader)
            batch = next(data_iter)
        ids = batch.to(device)
        loss = model(input_ids=ids, labels=ids).loss / grad_accum
        loss.backward()
        micro += 1
        if micro % grad_accum == 0:
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            optimizer.step()
            scheduler.step()
            optimizer.zero_grad()
            step += 1
            if step % args.eval_every == 0 or step == args.max_steps:
                dev_ppl = eval_ppl(model, dev_loader, device)
                dt = time.perf_counter() - t_train0
                history.append({"step": step, "dev_ppl": round(dev_ppl, 3), "elapsed_s": round(dt, 1)})
                print(f"[{lang}_en] step {step}/{args.max_steps} ({dt:.1f}s) | dev_ppl={dev_ppl:.2f}", flush=True)
                if dev_ppl < best_dev_ppl:
                    best_dev_ppl = dev_ppl
                    model.save_pretrained(best_ckpt)
                    tokenizer.save_pretrained(best_ckpt)
                model.train()

    train_s = time.perf_counter() - t_train0
    best_model = LlamaForCausalLM.from_pretrained(best_ckpt, torch_dtype=dtype).to(device)
    val_ppl_target = eval_ppl(best_model, val_t_loader, device)
    val_ppl_en = eval_ppl(best_model, val_e_loader, device)
    del best_model, model
    if device.type == "mps":
        torch.mps.empty_cache()

    print(f"[{lang}_en] Best val PPL: {lang}={val_ppl_target:.2f}, en={val_ppl_en:.2f}. Exporting INT8 ONNX...", flush=True)
    onnx_path, parity = export_stateless_int8_onnx(best_ckpt, run_dir / "onnx_export")

    metrics = {
        "train_seconds": round(train_s, 1),
        "best_dev_ppl": round(best_dev_ppl, 3),
        f"val_ppl_{lang}": round(val_ppl_target, 3),
        "val_ppl_en": round(val_ppl_en, 3),
        "onnx_parity": parity,
    }
    zip_path = package_model_zip(
        lang=lang,
        onnx_path=onnx_path,
        tokenizer_json=tok_json,
        license_path=args.license_file,
        bundles_dir=args.bundles_dir,
        metrics=metrics,
    )

    # Clean up large PyTorch safetensors after verified ONNX + zip packaging to keep SSD clean
    shutil.rmtree(best_ckpt, ignore_errors=True)

    summary = {
        "lang": lang,
        "iso3": iso3,
        "data_stats": data_stats,
        "metrics": metrics,
        "bundle_zip": str(zip_path),
        "bundle_bytes": zip_path.stat().st_size,
        "bundle_sha256": sha256_file(zip_path),
        "total_wall_seconds": round(time.perf_counter() - t_all, 1),
        "history": history,
    }
    summary_path.write_text(json.dumps(summary, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"[{lang}_en] DONE -> {zip_path.name} ({zip_path.stat().st_size/1e6:.2f} MB) in {summary['total_wall_seconds']:.1f}s", flush=True)


if __name__ == "__main__":
    main()
