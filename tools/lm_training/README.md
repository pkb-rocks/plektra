# Plektra Base Neural Language Model — Reproducible Training & Export (`tools/lm_training`)

This directory provides the **Corresponding Source** (GNU General Public License v3, `GPL-3.0-only`) to reproduce Plektra's compact from-scratch DE+EN neural language model (`R05a_27M_stateless_int8.onnx` + `tokenizer.json`) from open data.

## Licenses & Attribution

- **Training / export scripts & trained base model weights (`R05a`):** GNU General Public License, Version 3 (`GPL-3.0-only`, see repository root `LICENSE`).
- **Training corpus:** [Tatoeba](https://tatoeba.org/) German and English sentences (`sentences_detailed.tar.bz2`, `links.tar.bz2`), licensed under **Creative Commons Attribution 2.0 France (`CC BY 2.0 FR`)**, copyright Tatoeba contributors.
- **Inference runtime:** [ONNX Runtime](https://github.com/microsoft/onnxruntime) (`MIT` license).

## Model Specification (`R05a`)

- **Architecture:** Compact Llama-style causal LM trained from scratch (`26.75M` parameters, `num_layers=8`, `hidden_size=512`, `intermediate_size=1408`, `num_heads=8`, `num_kv_heads=2`, `max_position_embeddings=256`, tied embeddings).
- **Tokenizer:** `8,192`-token byte-level BPE trained strictly on `train_large_linkclean.jsonl` (`bpe_de_en_8k_linkclean/tokenizer.json`).
- **Export contract:** full-sequence logits `[1, sequence_length, 8192]`, from the evaluated R05a best checkpoint. The last-token-only benchmark export is incompatible with the current Kotlin loader.
- **Quantization:** Dynamic per-channel `QInt8` (`lm_head` excluded), ~`27 MB` uncompressed.
- **Published SHA-256 digests (`R05a`):**
  - `R05a_27M_stateless_int8.onnx`: `73c44ab802c4151608eefd5aa3da25909bdd4ac2c192074cc56b1ca4e42d9cf7`
  - `tokenizer.json`: `4c638b7d6e6b56d07d629112476e0920dd679a441c982827e23c3bb5b4efe4cf`

## Reproduction Pipeline

1. **Download Tatoeba exports** (`sentences_detailed.tar.bz2`, `links.tar.bz2`) from `https://downloads.tatoeba.org/exports/`.
2. **Build & link-clean the DE+EN training split** (`build_train_large.py`, `filter_translation_links.py`) so no author, exact text, 4-gram, or 1-hop translation link overlaps with evaluation splits.
3. **Train the 8k DE+EN byte-level BPE tokenizer** strictly on `train_large_linkclean.jsonl` (`train_compact_tokenizer.py`).
4. **Train the 26.75M compact Llama model from scratch** (`train_compact_30m.py --seed 20261209 --max-steps 4500 --lr 5e-4`).
5. **Export FP32 ONNX & quantize to per-channel INT8** (`export_onnx_parity.py`, `quantize_onnx_ablation.py`).

## Bundling in Direct Nightly APKs (without checking `.onnx` into Git)

Place `R05a_27M_stateless_int8.onnx` and `tokenizer.json` in `.local-work/bundled_lm/models/plektra_lm/` (or pass `-PPLEKTRA_BUNDLED_LM_DIR=<dir>`). Non-F-Droid Nightly Gradle builds automatically bundle those assets into `assets/models/plektra_lm/` and record them in the release CycloneDX SBOM (`plektra-sbom.cdx.json`). On first launch (after Direct Boot unlock), `BundledLmAssetExtractor` extracts them into `files/models/plektra_lm/` without overwriting any user-sideloaded model.
