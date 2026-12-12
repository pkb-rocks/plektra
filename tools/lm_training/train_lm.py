#!/usr/bin/env python3
"""Controlled domain-adaptation training script for Plektra Gate 2 (ROCm, CUDA, MPS or CPU).

Enforces:
- Strict split guard (only 'train' split allowed for training; 'dev' for loss monitoring).
- Full provenance logging (manifest SHA-256, seed, tokens processed, throughput, peak RAM).
- Pilot mode verifying load, finite loss/grads, checkpoint save & exact reload parity.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import random
import time
from datetime import datetime, timezone
from pathlib import Path

import psutil
import torch
from training_device import add_device_arguments, backend_name, select_device
from torch.utils.data import DataLoader, Dataset
from transformers import AutoModelForCausalLM, AutoTokenizer, get_cosine_schedule_with_warmup


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


class PackedLineDataset(Dataset):
    """Packs tokenized documents into fixed-length causal LM blocks (strictly train/dev)."""

    def __init__(
        self,
        jsonl_path: Path,
        tokenizer,
        seq_len: int = 128,
        max_docs: int | None = None,
        allowed_splits: tuple[str, ...] = ("train",),
        lang_filter: set[str] | None = None,
    ) -> None:
        eos_id = tokenizer.eos_token_id
        if eos_id is None:
            eos_id = tokenizer.pad_token_id or 0
        all_ids: list[int] = []
        docs_used = 0
        with jsonl_path.open("r", encoding="utf-8") as f:
            for line in f:
                if not line.strip():
                    continue
                row = json.loads(line)
                split = row.get("split", "")
                if split == "sealed_test":
                    raise RuntimeError("REFUSED: sealed_test must NEVER be loaded by train_lm.py")
                if allowed_splits and split not in allowed_splits:
                    continue
                if lang_filter and row.get("language") not in lang_filter:
                    continue
                ids = tokenizer.encode(row["text"], add_special_tokens=False)
                if not ids:
                    continue
                all_ids.extend(ids)
                all_ids.append(eos_id)
                docs_used += 1
                if max_docs is not None and docs_used >= max_docs:
                    break

        n_blocks = len(all_ids) // seq_len
        self.blocks = [
            all_ids[i * seq_len : (i + 1) * seq_len] for i in range(n_blocks)
        ]
        self.docs_used = docs_used
        self.total_tokens = n_blocks * seq_len

    def __len__(self) -> int:
        return len(self.blocks)

    def __getitem__(self, idx: int) -> torch.Tensor:
        return torch.tensor(self.blocks[idx], dtype=torch.long)


@torch.no_grad()
def eval_loss(model, loader, device: torch.device, max_batches: int = 40) -> float:
    model.eval()
    total_loss = 0.0
    count = 0
    for i, batch in enumerate(loader):
        if i >= max_batches:
            break
        batch = batch.to(device)
        out = model(input_ids=batch, labels=batch)
        total_loss += float(out.loss.item())
        count += 1
    model.train()
    return total_loss / max(count, 1)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--model-id", required=True)
    parser.add_argument("--cache-dir", type=Path, required=True)
    parser.add_argument("--train-jsonl", type=Path, required=True)
    parser.add_argument("--dev-jsonl", type=Path, required=True)
    parser.add_argument("--manifest-json", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--hypothesis", required=True)
    parser.add_argument("--seq-len", type=int, default=128)
    parser.add_argument("--batch-size", type=int, default=8)
    parser.add_argument("--grad-accum", type=int, default=4)
    parser.add_argument("--max-steps", type=int, default=300)
    parser.add_argument("--max-train-docs", type=int, default=None)
    parser.add_argument("--lr", type=float, default=5e-5)
    parser.add_argument("--weight-decay", type=float, default=0.01)
    parser.add_argument("--warmup-ratio", type=float, default=0.08)
    parser.add_argument("--seed", type=int, default=20261209)
    parser.add_argument("--eval-every", type=int, default=100)
    parser.add_argument("--pilot", action="store_true")
    parser.add_argument("--langs", type=str, default="de,en")
    add_device_arguments(parser)
    args = parser.parse_args()
    device, dtype = select_device(args.device, args.precision)

    if args.pilot:
        args.max_steps = min(args.max_steps, 40)
        args.eval_every = min(args.eval_every, 20)

    random.seed(args.seed)
    torch.manual_seed(args.seed)

    args.out_dir.mkdir(parents=True, exist_ok=True)

    t0 = time.perf_counter()
    tokenizer = AutoTokenizer.from_pretrained(
        args.model_id, cache_dir=str(args.cache_dir), local_files_only=True
    )
    if tokenizer.pad_token_id is None and tokenizer.eos_token_id is not None:
        tokenizer.pad_token = tokenizer.eos_token

    model = AutoModelForCausalLM.from_pretrained(
        args.model_id,
        cache_dir=str(args.cache_dir),
        local_files_only=True,
        torch_dtype=dtype,
    ).to(device)
    load_sec = time.perf_counter() - t0
    num_params = sum(p.numel() for p in model.parameters())

    lang_filter = {x.strip() for x in args.langs.split(",") if x.strip()}
    train_ds = PackedLineDataset(
        args.train_jsonl,
        tokenizer,
        seq_len=args.seq_len,
        max_docs=args.max_train_docs,
        allowed_splits=("train",),
        lang_filter=lang_filter,
    )
    dev_ds = PackedLineDataset(
        args.dev_jsonl,
        tokenizer,
        seq_len=args.seq_len,
        allowed_splits=("dev",),
        lang_filter=None,
    )
    train_loader = DataLoader(train_ds, batch_size=args.batch_size, shuffle=True, drop_last=True)
    dev_loader = DataLoader(dev_ds, batch_size=args.batch_size, shuffle=False, drop_last=False)

    initial_dev_loss = eval_loss(model, dev_loader, device)
    print(f"[{args.run_id}] Loaded {args.model_id} ({num_params/1e6:.1f}M params) on {device} ({dtype}) in {load_sec:.2f}s")
    print(f"[{args.run_id}] Train blocks={len(train_ds)} ({train_ds.total_tokens} tok), Dev blocks={len(dev_ds)}, init dev_loss={initial_dev_loss:.4f} (ppl={math.exp(min(initial_dev_loss,20)):.2f})")

    optimizer = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=args.weight_decay)
    warmup_steps = max(1, int(args.max_steps * args.warmup_ratio))
    scheduler = get_cosine_schedule_with_warmup(optimizer, warmup_steps, args.max_steps)

    model.train()
    optimizer.zero_grad()
    step = 0
    micro_step = 0
    tokens_processed = 0
    warmup_measured_tokens = 0
    warmup_start_t = None
    best_dev_loss = initial_dev_loss
    history: list[dict] = [
        {"step": 0, "dev_loss": round(initial_dev_loss, 5), "dev_ppl": round(math.exp(min(initial_dev_loss, 20)), 3)}
    ]
    running_loss = 0.0
    max_grad_norm = 0.0
    train_start_t = time.perf_counter()

    data_iter = iter(train_loader)
    while step < args.max_steps:
        try:
            batch = next(data_iter)
        except StopIteration:
            data_iter = iter(train_loader)
            batch = next(data_iter)

        batch = batch.to(device)
        out = model(input_ids=batch, labels=batch)
        loss = out.loss / args.grad_accum
        if not torch.isfinite(loss):
            raise RuntimeError(f"Non-finite loss at step {step}: {loss.item()}")
        loss.backward()
        running_loss += float(out.loss.item())
        micro_step += 1
        batch_tokens = int(batch.numel())
        tokens_processed += batch_tokens
        if step >= 5:
            if warmup_start_t is None:
                warmup_start_t = time.perf_counter()
            warmup_measured_tokens += batch_tokens

        if micro_step % args.grad_accum == 0:
            gn = float(torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0))
            if not math.isfinite(gn):
                raise RuntimeError(f"Non-finite grad norm at step {step}: {gn}")
            max_grad_norm = max(max_grad_norm, gn)
            optimizer.step()
            scheduler.step()
            optimizer.zero_grad()
            step += 1

            if step % max(1, args.eval_every // 2) == 0 or step == args.max_steps:
                avg_tr = running_loss / max(1, args.grad_accum * max(1, args.eval_every // 2))
                running_loss = 0.0
                if step % args.eval_every == 0 or step == args.max_steps:
                    dloss = eval_loss(model, dev_loader, device)
                    dppl = math.exp(min(dloss, 20))
                    rec = {
                        "step": step,
                        "tokens": tokens_processed,
                        "train_loss": round(avg_tr, 5),
                        "dev_loss": round(dloss, 5),
                        "dev_ppl": round(dppl, 3),
                        "lr": scheduler.get_last_lr()[0],
                    }
                    history.append(rec)
                    print(f"[{args.run_id}] step={step}/{args.max_steps} tok={tokens_processed} dev_loss={dloss:.4f} ppl={dppl:.2f}")
                    if dloss < best_dev_loss:
                        best_dev_loss = dloss
                        ckpt_dir = args.out_dir / "best_checkpoint"
                        model.save_pretrained(ckpt_dir)
                        tokenizer.save_pretrained(ckpt_dir)

    total_sec = time.perf_counter() - train_start_t
    steady_sec = (time.perf_counter() - warmup_start_t) if warmup_start_t else total_sec
    steady_tps = warmup_measured_tokens / max(steady_sec, 1e-6)

    final_ckpt = args.out_dir / "final_checkpoint"
    model.save_pretrained(final_ckpt)
    tokenizer.save_pretrained(final_ckpt)
    best_ckpt = args.out_dir / "best_checkpoint"
    if not best_ckpt.exists():
        best_ckpt = final_ckpt

    # Verify reload parity
    final_dev_loss = eval_loss(model, dev_loader, device)
    reloaded = AutoModelForCausalLM.from_pretrained(final_ckpt, torch_dtype=dtype).to(device)
    reloaded_dev_loss = eval_loss(reloaded, dev_loader, device)
    reload_abs_diff = abs(final_dev_loss - reloaded_dev_loss)

    rss_mb = psutil.Process(os.getpid()).memory_info().rss / (1024 * 1024)
    mps_alloc_mb = (
        torch.mps.current_allocated_memory() / (1024 * 1024)
        if device.type == "mps"
        else 0.0
    )

    summary = {
        "backend": backend_name(device),
        "precision": str(dtype),
        "torch_version": str(torch.__version__),
        "run_id": args.run_id,
        "timestamp_utc": datetime.now(timezone.utc).isoformat(),
        "hypothesis": args.hypothesis,
        "pilot": args.pilot,
        "model_id": args.model_id,
        "num_params": num_params,
        "device": str(device),
        "dtype": str(dtype),
        "manifest_sha256": sha256_file(args.manifest_json),
        "train_docs_used": train_ds.docs_used,
        "train_blocks": len(train_ds),
        "dev_blocks": len(dev_ds),
        "config": {
            "seq_len": args.seq_len,
            "batch_size": args.batch_size,
            "grad_accum": args.grad_accum,
            "max_steps": args.max_steps,
            "lr": args.lr,
            "weight_decay": args.weight_decay,
            "seed": args.seed,
            "langs": sorted(lang_filter),
        },
        "metrics": {
            "initial_dev_loss": round(initial_dev_loss, 5),
            "initial_dev_ppl": round(math.exp(min(initial_dev_loss, 20)), 3),
            "best_dev_loss": round(best_dev_loss, 5),
            "best_dev_ppl": round(math.exp(min(best_dev_loss, 20)), 3),
            "final_dev_loss": round(final_dev_loss, 5),
            "reloaded_dev_loss": round(reloaded_dev_loss, 5),
            "reload_abs_diff": round(reload_abs_diff, 6),
            "reload_parity_ok": reload_abs_diff < 1e-3,
            "tokens_processed": tokens_processed,
            "wall_time_sec": round(total_sec, 2),
            "steady_tokens_per_sec": round(steady_tps, 1),
            "max_grad_norm": round(max_grad_norm, 4),
            "process_rss_mb": round(rss_mb, 1),
            "mps_allocated_mb": round(mps_alloc_mb, 1),
        },
        "checkpoints": {
            "best": str(best_ckpt),
            "final": str(final_ckpt),
        },
        "history": history,
    }
    (args.out_dir / "train_summary.json").write_text(
        json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    print(json.dumps(summary["metrics"], indent=2))


if __name__ == "__main__":
    main()
