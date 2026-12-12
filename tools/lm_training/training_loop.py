"""Training loop for the two Plektra corpora, with resumable optimizer and sampler state."""
from __future__ import annotations

import math
import os
import time
from pathlib import Path

import torch
from torch.utils.data import DataLoader, Dataset
from transformers import (
    LlamaForCausalLM,
    PreTrainedTokenizerFast,
    get_cosine_schedule_with_warmup,
)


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
        self.blocks = torch.tensor(ids[:n_blocks * seq_len], dtype=torch.long).reshape(n_blocks, seq_len)

    def __len__(self) -> int:
        return len(self.blocks)

    def __getitem__(self, idx: int) -> torch.Tensor:
        return self.blocks[idx]


@torch.no_grad()
def eval_ppl(model: LlamaForCausalLM, loader: DataLoader, device: torch.device) -> float:
    model.eval()
    total_loss = 0.0
    n = 0
    for batch in loader:
        ids = batch.to(device)
        loss = model(input_ids=ids, labels=ids).loss
        total_loss += float(loss.item()) * len(ids)
        n += len(ids)
    if not n or not math.isfinite(total_loss):
        raise ValueError("Evaluation requires a non-empty dataset and finite loss")
    return math.exp(min(total_loss / n, 20.0))


def fit(model, tokenizer, train_loader, dev_loader, device, args, run_dir: Path, run_spec: dict,
        *, label: str, grad_accum: int, warmup: float, betas: tuple[float, float]):
    """Return the best model checkpoint and history, or None after a planned pause."""
    g = train_loader.generator
    resume_path = run_dir / "resume.pt"
    optimizer = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=0.05, betas=betas)
    scheduler = get_cosine_schedule_with_warmup(optimizer, max(1, int(args.max_steps * warmup)), args.max_steps)
    best_state = None
    best_dev_ppl = float("inf")
    best_ckpt = run_dir / "best_checkpoint"
    history = []
    step = 0
    micro = 0
    if not len(train_loader) or g is None:
        raise ValueError("Training data does not contain a complete batch")
    previous_seconds = 0.0
    epoch_state = g.get_state()
    epoch_offset = 0
    if args.resume:
        checkpoint = torch.load(resume_path, map_location="cpu", weights_only=True)
        precision = next(model.parameters()).dtype
        saved_precision = next(iter(checkpoint["model"].values())).dtype
        if saved_precision != precision:
            previous = {torch.float32: "fp32", torch.bfloat16: "bf16"}.get(saved_precision, saved_precision)
            raise ValueError(f"Checkpoint uses {saved_precision}. Resume with --precision {previous}.")
        if checkpoint["spec"] != run_spec:
            raise ValueError("Input files, tokenizer or training parameters differ from the checkpoint")
        model.load_state_dict(checkpoint["model"])
        optimizer.load_state_dict(checkpoint["optimizer"])
        scheduler.load_state_dict(checkpoint["scheduler"])
        step = checkpoint["step"]
        micro = step * grad_accum
        history = checkpoint["history"]
        best_dev_ppl = checkpoint["best_dev_ppl"]
        best_state = checkpoint["best_model"]
        previous_seconds = checkpoint["seconds"]
        epoch_state = checkpoint["epoch_state"]
        epoch_offset = checkpoint["epoch_offset"]
        g.set_state(epoch_state)
        del checkpoint
        print(f"[{label}] Resuming at step {step}/{args.max_steps}", flush=True)
    data_iter = iter(train_loader)
    for _ in range(epoch_offset):
        next(data_iter)
    t_train0 = time.perf_counter()
    model.train()
    optimizer.zero_grad()

    while step < args.max_steps:
        try:
            batch = next(data_iter)
        except StopIteration:
            epoch_state = g.get_state()
            epoch_offset = 0
            data_iter = iter(train_loader)
            batch = next(data_iter)
        epoch_offset += 1
        ids = batch.to(device)
        loss = model(input_ids=ids, labels=ids).loss / grad_accum
        loss.backward()
        micro += 1
        if micro % grad_accum == 0:
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0, error_if_nonfinite=True)
            optimizer.step()
            scheduler.step()
            optimizer.zero_grad()
            step += 1
            if step % args.eval_every == 0 or step == args.max_steps:
                dev_ppl = eval_ppl(model, dev_loader, device)
                dt = previous_seconds + time.perf_counter() - t_train0
                history.append({"step": step, "dev_ppl": round(dev_ppl, 3), "elapsed_s": round(dt, 1)})
                print(f"[{label}] step {step}/{args.max_steps} ({dt:.1f}s) | dev_ppl={dev_ppl:.2f}", flush=True)
                if dev_ppl < best_dev_ppl:
                    best_dev_ppl = dev_ppl
                    # Store both snapshots in one atomic checkpoint. A crash while saving a
                    # new best cannot leave it paired with the previous scheduler and history.
                    best_state = {k: v.detach().to(device="cpu", copy=True) for k, v in model.state_dict().items()}
                # Keep the epoch shuffle and offset, not just the model. The same next batch
                # is used after a move between Linux and macOS (the model has zero dropout).
                temporary = resume_path.with_suffix(".pt.tmp")
                torch.save({
                    "spec": run_spec, "step": step, "model": model.state_dict(), "best_model": best_state,
                    "optimizer": optimizer.state_dict(), "scheduler": scheduler.state_dict(),
                    "epoch_state": epoch_state, "epoch_offset": epoch_offset,
                    "history": history, "best_dev_ppl": best_dev_ppl, "seconds": dt,
                }, temporary)
                os.replace(temporary, resume_path)
                if step == args.pause_at:
                    print(f"[{label}] Saved step {step}. Resume with --resume.", flush=True)
                    return
                model.train()

    train_s = previous_seconds + time.perf_counter() - t_train0

    model.load_state_dict(best_state)
    model.save_pretrained(best_ckpt)
    tokenizer.save_pretrained(best_ckpt)
    return best_ckpt, history, best_dev_ppl, train_s
