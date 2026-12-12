#!/usr/bin/env python3
"""Train a configurable compact DE+EN Llama-style CausalLM strictly on train_large_linkclean.jsonl."""

from __future__ import annotations

import argparse
import json
import math
import os
import random
import shutil
import time
from datetime import datetime, timezone
from pathlib import Path

import psutil
import torch
from training_device import add_device_arguments, backend_name, select_device
from torch.utils.data import DataLoader
from transformers import LlamaConfig, LlamaForCausalLM, PreTrainedTokenizerFast, get_cosine_schedule_with_warmup

from train_lm import PackedLineDataset, eval_loss, sha256_file


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--tokenizer-dir", type=Path, required=True)
    parser.add_argument("--train-jsonl", type=Path, required=True)
    parser.add_argument("--dev-jsonl", type=Path, required=True)
    parser.add_argument("--manifest-json", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--hypothesis", required=True)
    parser.add_argument("--hidden-size", type=int, default=512)
    parser.add_argument("--intermediate-size", type=int, default=1408)
    parser.add_argument("--num-layers", type=int, default=8)
    parser.add_argument("--num-heads", type=int, default=8)
    parser.add_argument("--num-kv-heads", type=int, default=2)
    parser.add_argument("--seq-len", type=int, default=128)
    parser.add_argument("--batch-size", type=int, default=16)
    parser.add_argument("--grad-accum", type=int, default=2)
    parser.add_argument("--max-steps", type=int, default=4500)
    parser.add_argument("--lr", type=float, default=5e-4)
    parser.add_argument("--seed", type=int, default=20261209)
    parser.add_argument("--eval-every", type=int, default=750)
    add_device_arguments(parser)
    args = parser.parse_args()
    device, dtype = select_device(args.device, args.precision)

    random.seed(args.seed)
    torch.manual_seed(args.seed)
    args.out_dir.mkdir(parents=True, exist_ok=True)

    tokenizer = PreTrainedTokenizerFast.from_pretrained(args.tokenizer_dir)
    config = LlamaConfig(
        vocab_size=len(tokenizer),
        hidden_size=args.hidden_size,
        intermediate_size=args.intermediate_size,
        num_hidden_layers=args.num_layers,
        num_attention_heads=args.num_heads,
        num_key_value_heads=args.num_kv_heads,
        max_position_embeddings=256,
        rms_norm_eps=1e-5,
        tie_word_embeddings=True,
        bos_token_id=tokenizer.bos_token_id,
        eos_token_id=tokenizer.eos_token_id,
        pad_token_id=tokenizer.pad_token_id,
    )
    model = LlamaForCausalLM(config).to(device=device, dtype=dtype)
    num_params = sum(p.numel() for p in model.parameters())

    train_ds = PackedLineDataset(args.train_jsonl, tokenizer, seq_len=args.seq_len, allowed_splits=("train",))
    dev_ds = PackedLineDataset(args.dev_jsonl, tokenizer, seq_len=args.seq_len, allowed_splits=("dev",))
    g = torch.Generator()
    g.manual_seed(args.seed)
    train_loader = DataLoader(train_ds, batch_size=args.batch_size, shuffle=True, drop_last=True, generator=g)
    dev_loader = DataLoader(dev_ds, batch_size=args.batch_size, shuffle=False, drop_last=False)

    init_dev_loss = eval_loss(model, dev_loader, device)
    print(f"[{args.run_id}] Compact Llama ({num_params/1e6:.2f}M params, vocab={len(tokenizer)}, seed={args.seed}) on {device} ({dtype})")
    print(f"[{args.run_id}] Train blocks={len(train_ds)} ({train_ds.total_tokens} tok), Dev blocks={len(dev_ds)}, init_dev_loss={init_dev_loss:.4f}")

    optimizer = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=0.05)
    warmup_steps = max(1, int(args.max_steps * 0.06))
    scheduler = get_cosine_schedule_with_warmup(optimizer, warmup_steps, args.max_steps)

    model.train()
    optimizer.zero_grad()
    step = 0
    micro_step = 0
    tokens_processed = 0
    warmup_measured_tokens = 0
    warmup_start_t = None
    best_dev_loss = init_dev_loss
    history = [{"step": 0, "dev_loss": round(init_dev_loss, 5), "dev_ppl": round(math.exp(min(init_dev_loss, 20)), 3)}]
    t0 = time.perf_counter()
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
            raise RuntimeError(f"Non-finite loss at step {step}")
        loss.backward()
        micro_step += 1
        bt = int(batch.numel())
        tokens_processed += bt
        if step >= 10:
            if warmup_start_t is None:
                warmup_start_t = time.perf_counter()
            warmup_measured_tokens += bt
        if micro_step % args.grad_accum == 0:
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            optimizer.step()
            scheduler.step()
            optimizer.zero_grad()
            step += 1
            if step % args.eval_every == 0 or step == args.max_steps:
                dloss = eval_loss(model, dev_loader, device)
                dppl = math.exp(min(dloss, 20))
                history.append({"step": step, "tokens": tokens_processed, "dev_loss": round(dloss, 5), "dev_ppl": round(dppl, 3)})
                print(f"[{args.run_id}] step={step}/{args.max_steps} tok={tokens_processed} dev_loss={dloss:.4f} ppl={dppl:.2f}")
                if dloss < best_dev_loss:
                    best_dev_loss = dloss
                    ckpt = args.out_dir / "best_checkpoint"
                    model.save_pretrained(ckpt)
                    tokenizer.save_pretrained(ckpt)
                    tok_prov_src = args.tokenizer_dir / "tokenizer_provenance.json"
                    if tok_prov_src.is_file():
                        shutil.copy2(tok_prov_src, ckpt / "tokenizer_provenance.json")

    wall_sec = time.perf_counter() - t0
    steady_sec = (time.perf_counter() - warmup_start_t) if warmup_start_t else wall_sec
    steady_tps = warmup_measured_tokens / max(steady_sec, 1e-6)

    final_ckpt = args.out_dir / "final_checkpoint"
    model.save_pretrained(final_ckpt)
    tokenizer.save_pretrained(final_ckpt)
    tok_prov_src = args.tokenizer_dir / "tokenizer_provenance.json"
    if tok_prov_src.is_file():
        shutil.copy2(tok_prov_src, final_ckpt / "tokenizer_provenance.json")
    best_ckpt = args.out_dir / "best_checkpoint"
    if not best_ckpt.exists():
        best_ckpt = final_ckpt
        if tok_prov_src.is_file() and not (best_ckpt / "tokenizer_provenance.json").is_file():
            shutil.copy2(tok_prov_src, best_ckpt / "tokenizer_provenance.json")

    tokenizer_json_path = args.tokenizer_dir / "tokenizer.json"
    tokenizer_provenance = (
        json.loads(tok_prov_src.read_text(encoding="utf-8"))
        if tok_prov_src.is_file()
        else None
    )

    summary = {
        "backend": backend_name(device),
        "precision": str(dtype),
        "torch_version": str(torch.__version__),
        "run_id": args.run_id,
        "timestamp_utc": datetime.now(timezone.utc).isoformat(),
        "hypothesis": args.hypothesis,
        "seed": args.seed,
        "num_params": num_params,
        "vocab_size": len(tokenizer),
        "tokenizer_dir": str(args.tokenizer_dir.resolve()),
        "tokenizer_json_sha256": sha256_file(tokenizer_json_path) if tokenizer_json_path.is_file() else None,
        "tokenizer_provenance": tokenizer_provenance,
        "train_jsonl": str(args.train_jsonl),
        "train_jsonl_sha256": sha256_file(args.train_jsonl),
        "manifest_sha256": sha256_file(args.manifest_json),
        "metrics": {
            "best_dev_loss": round(best_dev_loss, 5),
            "best_dev_ppl": round(math.exp(min(best_dev_loss, 20)), 3),
            "tokens_processed": tokens_processed,
            "wall_time_sec": round(wall_sec, 2),
            "steady_tokens_per_sec": round(steady_tps, 1),
            "process_rss_mb": round(psutil.Process(os.getpid()).memory_info().rss / (1024 * 1024), 1),
            "mps_allocated_mb": round(torch.mps.current_allocated_memory() / (1024 * 1024), 1) if device.type == "mps" else 0.0,
        },
        "checkpoints": {"best": str(best_ckpt), "final": str(final_ckpt)},
        "history": history,
    }
    (args.out_dir / "train_summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(summary["metrics"], indent=2))


if __name__ == "__main__":
    main()
