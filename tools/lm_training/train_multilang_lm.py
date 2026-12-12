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
import random
import re
import tarfile
import time
import unicodedata
import urllib.request
from pathlib import Path

import torch
from package_model import LANG_META, package_model_zip, training_source
from sanitize_and_export_onnx import export_clean_int8
from tokenizers import Tokenizer, decoders, models, pre_tokenizers, trainers
from torch.utils.data import DataLoader
from training_device import add_device_arguments, backend_name, select_device
from training_loop import PackedDataset, eval_ppl, fit
from transformers import (
    LlamaConfig,
    LlamaForCausalLM,
    PreTrainedTokenizerFast,
)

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
            if parts[1] != ("eng" if lang_code == "en" else LANG_META[lang_code]["iso3"]):
                raise ValueError(f"Unexpected language column in {bz2_path.name}")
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


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--lang", choices=sorted(LANG_META), required=True, help="ISO-639-1 target language (e.g. it, fr, es, pt, nl, pl, ru)")
    ap.add_argument("--tatoeba-iso", default="", help="Optional ISO-639-3 override (e.g. ita, fra)")
    ap.add_argument("--raw-dir", type=Path, required=True)
    ap.add_argument("--out-root", type=Path, required=True)
    ap.add_argument("--bundles-dir", type=Path, required=True)
    ap.add_argument("--license-file", type=Path, default=Path("LICENSE"))
    ap.add_argument("--max-steps", type=int, default=3500)
    ap.add_argument("--lr", type=float, default=5e-4)
    ap.add_argument("--seed", type=int, default=20261210)
    ap.add_argument("--eval-every", type=int, default=700)
    ap.add_argument("--resume", action="store_true", help="Continue from the last evaluation in this run directory")
    ap.add_argument("--train-only", action="store_true", help="Keep checkpoints without exporting or packaging")
    ap.add_argument("--pause-at", type=int, help="Stop after saving a checkpoint at this evaluation step")
    add_device_arguments(ap)
    args = ap.parse_args()
    if args.max_steps <= 0 or args.eval_every <= 0 or not 0 < args.lr < 1:
        ap.error("Positive step counts and a learning rate between 0 and 1 are required")
    if args.pause_at is not None and not (0 < args.pause_at < args.max_steps and args.pause_at % args.eval_every == 0):
        ap.error("--pause-at must be an evaluation boundary before --max-steps")
    source = training_source(Path(__file__).name)
    device, dtype = select_device(args.device, args.precision)

    lang = args.lang.lower()
    iso3 = LANG_META[lang]["iso3"]
    if args.tatoeba_iso and args.tatoeba_iso != iso3:
        ap.error(f"Expected ISO code {iso3} for {lang}")
    run_dir = args.out_root / f"lm_{lang}_en"
    run_dir.mkdir(parents=True, exist_ok=True)

    summary_path = run_dir / "summary.json"
    resume_path = run_dir / "resume.pt"
    if args.resume and not resume_path.is_file():
        ap.error(f"No resume checkpoint at {resume_path}")
    if not args.resume and (resume_path.exists() or summary_path.exists()):
        ap.error("This run already exists. Choose a new --out-root or use --resume.")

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
    input_hashes = {path.name: sha256_file(path) for path in (target_bz2, en_bz2, links_bz2)}
    tok_json = tok_dir / "tokenizer.json"
    if not args.resume:
        print(f"[{lang}_en] Training 8k byte-level BPE tokenizer on the training split...", flush=True)
        train_bpe_tokenizer([r["text"] for r in train_rows], tok_dir, vocab_size=8192)
    run_spec = {
        "source": source, "precision": str(dtype),
        "lang": lang, "seed": args.seed, "max_steps": args.max_steps, "lr": args.lr,
        "eval_every": args.eval_every, "input_sha256": input_hashes, "tokenizer_sha256": sha256_file(tok_json),
        "version": 2,
    }
    tokenizer = PreTrainedTokenizerFast.from_pretrained(tok_dir)

    random.seed(args.seed)
    torch.manual_seed(args.seed)

    train_ds = PackedDataset([r["text"] for r in train_rows], tokenizer, seq_len=128)
    dev_ds = PackedDataset([r["text"] for r in dev_rows], tokenizer, seq_len=128)
    val_t_ds = PackedDataset([r["text"] for r in val_rows if r["lang"] == lang], tokenizer, seq_len=128)
    val_e_ds = PackedDataset([r["text"] for r in val_rows if r["lang"] == "en"], tokenizer, seq_len=128)

    del target_rows, en_rows, train_rows, dev_rows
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

    trained = fit(model, tokenizer, train_loader, dev_loader, device, args, run_dir, run_spec,
                  label=f"{lang}_en", grad_accum=2, warmup=0.06, betas=(0.9, 0.999))
    if trained is None:
        return
    best_ckpt, history, best_dev_ppl, train_s = trained
    best_model = LlamaForCausalLM.from_pretrained(best_ckpt, torch_dtype=dtype).to(device)
    val_ppl_target = eval_ppl(best_model, val_t_loader, device)
    val_ppl_en = eval_ppl(best_model, val_e_loader, device)
    del best_model, model
    if device.type == "mps":
        torch.mps.empty_cache()
    elif device.type == "cuda":
        torch.cuda.empty_cache()

    if args.train_only:
        report = {"run": run_spec, "backend": backend_name(device), "precision": str(dtype),
                  "history": history, "train_seconds": train_s, "val_target": val_ppl_target, "val_en": val_ppl_en}
        (run_dir / "training.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print(json.dumps(report), flush=True)
        return

    print(f"[{lang}_en] Best val PPL: {lang}={val_ppl_target:.2f}, en={val_ppl_en:.2f}. Exporting INT8 ONNX...", flush=True)
    onnx_path = run_dir / "onnx_export" / "model_stateless_int8.onnx"
    prompts = []
    for language in (lang, "en"):
        phrases = [r["text"].split() for r in val_rows if r["lang"] == language]
        if not phrases:
            raise ValueError(f"No parity prompts for {language}")
        prompts.extend(" ".join(words[:max(2, len(words) // 2)]) for words in phrases[:50])
    export = export_clean_int8(best_ckpt, onnx_path, parity_prompts=prompts, languages=[lang, "en"])

    metrics = {
        "train_seconds": round(train_s, 1),
        "best_dev_ppl": round(best_dev_ppl, 3),
        f"val_ppl_{lang}": round(val_ppl_target, 3),
        "val_ppl_en": round(val_ppl_en, 3),
        "onnx_parity": export["parity"],
        "onnx_sha256": export["contract"]["sha256"],
    }
    zip_path = package_model_zip(
        lang=lang,
        onnx_path=onnx_path,
        tokenizer_json=tok_json,
        license_path=args.license_file,
        bundles_dir=args.bundles_dir,
        metrics=metrics,
        training=run_spec,
    )

    summary = {
        "backend": backend_name(device),
        "precision": str(dtype),
        "torch_version": str(torch.__version__),
        "lang": lang,
        "iso3": iso3,
        "data_stats": data_stats,
        "run": run_spec,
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
