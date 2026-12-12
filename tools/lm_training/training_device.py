"""Device selection shared by the Plektra training and benchmark entry points."""
from __future__ import annotations

import argparse

import torch


def add_device_arguments(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--device", choices=("auto", "rocm", "cuda", "mps", "cpu"), default="auto",
                        help="Auto prefers the local accelerator. A named backend must be available.")
    parser.add_argument("--precision", choices=("auto", "fp32", "bf16"), default="auto",
                        help="Auto uses BF16 on Apple Silicon and FP32 on other devices.")


def select_device(requested: str, precision: str) -> tuple[torch.device, torch.dtype]:
    # PyTorch exposes both the AMD/HIP and NVIDIA builds through torch.cuda.
    gpu = "rocm" if torch.version.hip else "cuda"
    if requested == "auto":
        if torch.cuda.is_available():
            requested = gpu
        elif torch.backends.mps.is_available():
            requested = "mps"
        else:
            requested = "cpu"

    if requested in ("rocm", "cuda"):
        if requested != gpu or not torch.cuda.is_available():
            raise RuntimeError(f"No usable {requested} device in PyTorch {torch.__version__}. "
                               "Check the installed wheel and the GPU visible to this process.")
        device = torch.device("cuda")
    elif requested == "mps":
        if not torch.backends.mps.is_available():
            raise RuntimeError("MPS is unavailable in this PyTorch installation.")
        device = torch.device("mps")
    elif requested == "cpu":
        device = torch.device("cpu")
    else:
        raise ValueError(f"Unknown backend {requested!r}")

    if precision == "auto":
        precision = "bf16" if requested == "mps" else "fp32"
    dtype = {"fp32": torch.float32, "bf16": torch.bfloat16}[precision]
    print(f"Training backend={requested}, precision={precision}, torch={torch.__version__}", flush=True)
    return device, dtype


def backend_name(device: torch.device) -> str:
    if device.type == "cuda" and torch.version.hip:
        return "rocm"
    return device.type


def synchronize(device: torch.device) -> None:
    if device.type == "cuda":
        torch.cuda.synchronize(device)
    elif device.type == "mps":
        torch.mps.synchronize()
