#!/usr/bin/env python3
"""Build a stateless bilingual language pack from a verified training artifact."""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import subprocess
import tempfile
import zipfile
from pathlib import Path

import onnx
from sanitize_and_export_onnx import sha256_file, verify_onnx_contract

ROOT = Path(__file__).resolve().parents[2]
UPSTREAM = "https://github.com/pkb-rocks/plektra"
ONNX = "model_stateless_int8.onnx"
TOKENIZER = "tokenizer.json"
# One-time migration of original bilingual exports. Their recorded HEAD predates
# the untracked trainer. Pin its byte-exact import and only the known archives.
LEGACY_REVISION = "7eb7760f135e34f47112679380a55dab5fa19394"
LEGACY_SCRIPT_HASH = "8ee7dc7af769a2b3e91ca3ad1be697759bf41b580a50d08b9bbcb0e637dc2fca"
LEGACY_ARCHIVES = {
    "es": "d18c06642511bf42acbd5c978eb579c7e0238a114cdc15f16bd9c539d2faf352",
    "fr": "b3dd6b43dd5f9bcd31d28cefd3fd102b71d59d72712bd11b3b7eed2bc1b57ccb",
    "it": "75fe310d40bbe09beca43aa531ccec1dc182ce4643da0656d5ba36b1a4bda0d0",
    "nl": "3fbbaffed9bc00d04c5216e3c0b73d8d17788c29860de87c4cdb7f975a7b5415",
    "pl": "9f0f2a225fa808e2fbea27ce8463c52c8a625057d8cb65cbc7cf3f7e1650d6af",
    "pt": "ff235dd24150e68158d94b721da6a29cfaf0f4d7dfa10353f6f93ca74844485f",
    "ru": "a74010c2dab9da400133dc620fdc3d63e7ddedc41df67cc5cb0b9e4b00fc912d"
}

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

def strip_export_paths(path: Path) -> None:
    """Remove machine-specific PyTorch call stacks without touching graph operators or weights."""
    model = onnx.load(path, load_external_data=False)
    for node in model.graph.node:
        preserved = [prop for prop in node.metadata_props if prop.key != "pkg.torch.onnx.stack_trace"]
        del node.metadata_props[:]
        node.metadata_props.extend(preserved)
    data = model.SerializeToString()
    if any(prefix in data for prefix in (b"/Users/", b"/home/", b"/private/var/", b"/tmp/")):
        raise ValueError("Local paths remain in model metadata")
    onnx.checker.check_model(model)
    path.write_bytes(data)


def source_reference(script: str, revision: str) -> dict:
    if script not in {"train_multilang_lm.py", "train_refined_lm.py"}:
        raise ValueError("Unknown training source")
    if not re.fullmatch(r"[a-f0-9]{40}", revision):
        raise ValueError("A full training commit ID is required")
    name = f"tools/lm_training/{script}"
    source = subprocess.check_output(["git", "show", f"{revision}:{name}"], cwd=ROOT)
    digest = hashlib.sha256(source).hexdigest()
    if revision == LEGACY_REVISION:
        if digest != LEGACY_SCRIPT_HASH:
            raise ValueError("Original trainer hash mismatch")
    reference = {"repository": UPSTREAM, "gitRevision": revision, "script": name, "scriptSha256": digest}
    if revision != LEGACY_REVISION:
        modules = ("training_loop.py", "training_device.py", "sanitize_and_export_onnx.py", "package_model.py")
        reference["moduleSha256"] = {
            module: hashlib.sha256(subprocess.check_output(
                ["git", "show", f"{revision}:tools/lm_training/{module}"], cwd=ROOT
            )).hexdigest() for module in modules
        }
    return reference


def training_source(script: str) -> dict:
    """Capture the actual source before loading the corpus, also on resume."""
    revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    source = source_reference(script, revision)
    for name, digest in {script: source["scriptSha256"], **source["moduleSha256"]}.items():
        if digest != sha256_file(ROOT / "tools/lm_training" / name):
            raise ValueError(f"Commit changes to {name} before training")
    return source


def verified_training_source(training: dict) -> dict:
    script = "train_refined_lm.py" if "languages" in training else "train_multilang_lm.py"
    recorded = training.get("source", {})
    revision = recorded.get("gitRevision", "")
    if revision == LEGACY_REVISION or source_reference(script, revision) != recorded:
        raise ValueError("Training source does not match the recorded revision")
    return recorded


def write_archive(output: Path, members: dict[str, bytes]) -> None:
    """Do not encode export paths, timestamps, file modes or filesystem order."""
    output.parent.mkdir(exist_ok=True, parents=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
        path = Path(tmp) / output.name
        with zipfile.ZipFile(path, "w") as archive:
            for name in sorted(members):
                entry = zipfile.ZipInfo(name)
                entry.create_system = 3
                entry.external_attr = 0o100644 << 16
                archive.writestr(entry, members[name], compress_type=zipfile.ZIP_DEFLATED, compresslevel=6)
        digest = sha256_file(path)
        checksum = path.with_suffix(".zip.sha256")
        checksum.write_bytes(f"{digest}  {path.name}\n".encode("ascii"))
        for item in (path, checksum):
            dest = output.with_name(item.name)
            if dest.exists() and sha256_file(dest) != sha256_file(item):
                raise FileExistsError(f"Different content at {dest}. Use a fresh output directory.")
        for item in (path, checksum):
            dest = output.with_name(item.name)
            if not dest.exists():
                item.replace(dest)


def package_model_zip(lang: str, onnx_path: Path, tokenizer_json: Path, license_path: Path,
                      bundles_dir: Path, metrics: dict, training: dict, *, legacy: bool = False) -> Path:
    git = ["git", "-C", str(ROOT)]
    if subprocess.check_output(git + ["status", "--porcelain", "--", "tools/lm_training", "LICENSE"]):
        raise ValueError("Commit the training sources before release packaging")
    head = subprocess.check_output(git + ["rev-parse", "HEAD"], text=True).strip()
    if sha256_file(license_path) != sha256_file(ROOT / "LICENSE"):
        raise ValueError("Use the repository GPLv3 license")
    source = source_reference("train_multilang_lm.py", LEGACY_REVISION) if legacy else verified_training_source(training)
    model_id = f"{lang}_en"
    if legacy and training != {"originalArchiveSha256": LEGACY_ARCHIVES[lang]}:
        raise ValueError("Unrecognized original model")
    if not legacy and training.get("tokenizer_sha256") != sha256_file(tokenizer_json):
        raise ValueError("Tokenizer differs from the training run")
    if not legacy and (not metrics["onnx_parity"]["passed"] or metrics["onnx_sha256"] != sha256_file(onnx_path)):
        raise ValueError("Export does not match the validated weights")
    vocab = json.loads(tokenizer_json.read_bytes())["model"]
    if vocab["type"] != "BPE" or set(vocab["vocab"].values()) != set(range(8192)):
        raise ValueError("Android bilingual models require an 8192-entry BPE vocabulary")
    contract = verify_onnx_contract(onnx_path, expected_vocab=8192)
    if not contract["all_seq_shapes_valid"] or contract["leak_count"]:
        raise ValueError("Incompatible or unstripped export")
    meta = {
        "schemaVersion": 1, "id": model_id, "version": "1.0.0" if legacy else "2.0.0",
        "name": LANG_META[lang]["name"], "nativeName": LANG_META[lang]["native"],
        "languages": [lang, "en"], "architecture": "llama-27m-int8", "license": "GPL-3.0-only",
        "upstreamCorpus": "Tatoeba (CC BY 2.0 FR)", "onnxFile": ONNX, "tokenizerFile": TOKENIZER,
        "onnxSha256": contract["sha256"], "tokenizerSha256": sha256_file(tokenizer_json),
        "correspondingSource": source, "packagingRevision": head, "training": training, "metrics": metrics,
    }
    if legacy:
        meta["historicalMetrics"] = meta.pop("metrics")
        meta["onnxBytes"] = onnx_path.stat().st_size
    link = f"{UPSTREAM}/blob/{source['gitRevision']}/{source['script']}"
    card = f"""# Plektra · {meta['name']}

Local word prediction and correction ranking. The keyboard supplies spelling candidates
and decides when to preserve the original input. Predictions can be incorrect.

* {lang} and en. 26.75M parameters, eight transformer layers, 512 hidden units,
  8 attention heads and 2 KV heads, tied embeddings, 256 positions, 8192 BPE tokens.
* Trained from scratch on filtered sentences and translation links from
  [Tatoeba](https://tatoeba.org/en/downloads), © Tatoeba contributors,
  [CC BY 2.0 FR](https://creativecommons.org/licenses/by/2.0/fr/).
* Weights and source are distributed under GPL-3.0-only. See LICENSE.
* [Training source]({link}), SHA-256 {source['scriptSha256']}.
* [Export and packaging notes]({UPSTREAM}/tree/{head}/tools/lm_training).
* ONNX SHA-256 {meta['onnxSha256']}. Tokenizer SHA-256 {meta['tokenizerSha256']}.

See model_meta.json for training and validation details. Timing reflects the export host.
"""
    if legacy:
        card += "\nThe original trainer was archived after training. Export stack traces were removed.\n"
        card += ("Historical measurements describe the original unstripped export. Perplexity used unweighted "
                 "batch losses. Parity covered only the final position of ten English prompts. "
                 "These data may overlap with later test sets. The current byte count is onnxBytes.\n")
    target = bundles_dir / f"plektra_lm_{model_id}.zip"
    write_archive(target, {
        ONNX: onnx_path.read_bytes(), TOKENIZER: tokenizer_json.read_bytes(),
        "model_meta.json": (json.dumps(meta, indent=2, ensure_ascii=False, sort_keys=True,
                                       allow_nan=False) + "\n").encode(),
        "MODEL_CARD.md": card.encode(), "LICENSE": license_path.read_bytes(),
    })
    return target


def repackage_legacy(archive: Path, dest: Path) -> Path:
    digest = sha256_file(archive)
    lang = next((lang for lang, sha in LEGACY_ARCHIVES.items() if sha == digest), None)
    if lang is None:
        raise ValueError("Unknown legacy archive, or the incompatible single-position DE export")
    with tempfile.TemporaryDirectory() as tmp, zipfile.ZipFile(archive) as source:
        metadata = json.loads(source.read("model_meta.json"))
        if metadata["id"] != f"{lang}_en":
            raise ValueError("Language ID mismatch")
        weights = Path(tmp) / ONNX
        tokenizer = Path(tmp) / TOKENIZER
        weights.write_bytes(source.read(ONNX))
        tokenizer.write_bytes(source.read(TOKENIZER))
        if metadata["onnxSha256"] != sha256_file(weights) or metadata["tokenizerSha256"] != sha256_file(tokenizer):
            raise ValueError("Original payload mismatch")
        strip_export_paths(weights)
        return package_model_zip(lang, weights, tokenizer, ROOT / "LICENSE", dest, metadata["metrics"],
                                 {"originalArchiveSha256": digest}, legacy=True)


def package_refined(run: Path, dest: Path) -> Path:
    summary = json.loads((run / "summary.json").read_bytes())
    spec = summary["run"]
    lang, secondary = spec["languages"]
    if secondary != "en" or lang not in LANG_META or summary["data"]["model_id"] != f"{lang}_en":
        raise ValueError("This installer supports bilingual packs with English as the second language")
    weights = run / "onnx_export" / ONNX
    metrics = summary["metrics"]
    if (not metrics["onnx_contract_valid"] or metrics["onnx_leak_count"] or
            metrics["onnx_sha256"] != sha256_file(weights) or not metrics["onnx_parity"]["passed"]):
        raise ValueError("Export did not pass validation or no longer matches the run")
    return package_model_zip(lang, weights, run / "tokenizer" / TOKENIZER, ROOT / "LICENSE", dest, metrics, spec)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--legacy-zip", type=Path)
    source.add_argument("--refined-run", type=Path)
    parser.add_argument("--bundles-dir", type=Path, required=True)
    args = parser.parse_args()
    if args.refined_run:
        path = package_refined(args.refined_run, args.bundles_dir)
    else:
        path = repackage_legacy(args.legacy_zip, args.bundles_dir)
    print(path.name, sha256_file(path))


if __name__ == "__main__":
    main()
