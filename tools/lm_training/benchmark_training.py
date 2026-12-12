#!/usr/bin/env python3
"""Compare training throughput on identical compact models and synthetic token batches."""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import time

import torch
import transformers
from training_device import (
    add_device_arguments,
    backend_name,
    select_device,
    synchronize,
)
from transformers import LlamaConfig, LlamaForCausalLM, get_cosine_schedule_with_warmup


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    add_device_arguments(parser)
    parser.add_argument("--warmup", type=int, default=5)
    parser.add_argument("--steps", type=int, default=30)
    parser.add_argument("--batch-size", type=int, default=16)
    parser.add_argument("--grad-accum", type=int, default=2)
    parser.add_argument("--seed", type=int, default=20261210)
    args = parser.parse_args()
    if min(args.warmup, args.steps, args.batch_size, args.grad_accum) < 1:
        parser.error("Warmup, steps, batch size and accumulation must all be positive.")

    device, dtype = select_device(args.device, args.precision)
    torch.manual_seed(args.seed)
    config = LlamaConfig(vocab_size=8192, hidden_size=512, intermediate_size=1408,
                         num_hidden_layers=8, num_attention_heads=8, num_key_value_heads=2,
                         max_position_embeddings=256, rms_norm_eps=1e-5, tie_word_embeddings=True,
                         bos_token_id=1, eos_token_id=2, pad_token_id=0)
    model = LlamaForCausalLM(config).to(device=device, dtype=dtype).train()
    optimizer = torch.optim.AdamW(model.parameters(), lr=5e-4, weight_decay=0.05)
    scheduler = get_cosine_schedule_with_warmup(optimizer, 210, 3500)
    batches = torch.randint(0, config.vocab_size,
                            (args.warmup + args.steps, args.grad_accum, args.batch_size, 128),
                            generator=torch.Generator().manual_seed(args.seed))
    losses = []
    norms = []
    for step, microbatches in enumerate(batches):
        if step == args.warmup:
            synchronize(device)
            start = time.perf_counter()
        optimizer.zero_grad(set_to_none=True)
        for batch in microbatches:
            ids = batch.to(device)
            loss = model(input_ids=ids, labels=ids).loss
            losses.append(loss.detach())
            (loss / args.grad_accum).backward()
        norms.append(torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0))
        optimizer.step()
        scheduler.step()

    synchronize(device)
    elapsed = time.perf_counter() - start
    values = torch.stack(losses).float().cpu().tolist()
    grad_norms = torch.stack(norms).float().cpu().tolist()
    if not all(map(math.isfinite, values + grad_norms)) or min(grad_norms) <= 0:
        raise RuntimeError("Non-finite training loss or invalid gradient norm")
    result = {
        **vars(args), "backend": backend_name(device), "dtype": str(dtype),
        "torch": torch.__version__, "transformers": transformers.__version__,
        "parameters": sum(p.numel() for p in model.parameters()),
        "input_sha256": hashlib.sha256(batches.numpy().tobytes()).hexdigest(),
        "elapsed_seconds": round(elapsed, 4), "loss_first": values[0], "loss_last": values[-1],
        "tokens_per_second": round(args.steps * args.grad_accum * args.batch_size * 128 / elapsed, 1),
    }
    if device.type == "cuda":
        result.update(gpu=torch.cuda.get_device_name(device), hip=torch.version.hip,
                      peak_allocated_bytes=torch.cuda.max_memory_allocated(device))
    elif device.type == "mps":
        result["allocated_bytes_at_end"] = torch.mps.current_allocated_memory()
    print(json.dumps(result, sort_keys=True))


if __name__ == "__main__":
    main()
