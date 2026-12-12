# Plektra language models

The keyboard uses local dictionaries immediately. Bilingual neural models are optional
downloads. One model pairs English with one other language. For German, English and
French in the same input style, install both German + English and French + English,
then select the corresponding dictionaries. Android can keep two model sessions loaded.

## Source and attribution

* The scripts, the original synthetic regression cases and the model weights are
  distributed under [GPL-3.0-only](../../LICENSE).
* The training text and translation links come from [Tatoeba](https://tatoeba.org/en/downloads),
  © Tatoeba contributors, [CC BY 2.0 FR](https://creativecommons.org/licenses/by/2.0/fr/).
  We normalize, filter and split the sentences and use training-only translation
  pairs to generate mixed-language examples. Keep the upstream files and their
  hashes for a repeatable run. Public exports change over time.
* Each archive has a model card, the full license, the byte-level BPE tokenizer,
  the ONNX graph and model_meta.json. The latter records the trainer's revision
  and digest, packaging revision, payload digests and metrics. The packaging
  revision also contains the shared training and export modules.
* The original Spanish, Italian, Dutch, Polish, Portuguese and Russian pairs use the
  [archived trainer](https://github.com/pkb-rocks/plektra/blob/7eb7760f135e34f47112679380a55dab5fa19394/tools/lm_training/train_multilang_lm.py)
  with its original defaults, including 3,500 steps and seed 20261210. It was
  archived after training. The original snapshots of those corpora are not
  pinned. The migration command below checks the original archive digest and
  strips machine-specific stack traces without changing operators or weights.

## Environment

Run these commands from a clean checkout at the desired revision. Keep checkpoints
and training data outside the repository. The Python examples use a dedicated
environment. Install the PyTorch wheel appropriate for the host first.

```sh
work="$HOME/plektra-training"
mkdir -p "$work/raw"
uv venv --python 3.12 "$work/venv"
. "$work/venv/bin/activate"

# Linux with a compatible AMD stack, as tested on an RX 6800
uv pip install --index-url https://download.pytorch.org/whl/rocm7.1 torch==2.12.1+rocm7.1

# On Apple Silicon use the macOS wheel instead of the ROCm command above
# uv pip install torch

uv pip install -r tools/lm_training/requirements-training.txt
python -m unittest discover -s tools/lm_training -p 'test_*.py'
python tools/lm_training/benchmark_training.py --device auto --precision auto
```

Auto selection uses the local PyTorch accelerator when available, otherwise CPU.
Request `--device rocm`, `cuda`, `mps` or `cpu` to require a specific backend.
Auto precision chooses FP32 on Linux and BF16 on MPS. Compare the same benchmark
with `--precision fp32` and `--precision bf16` on your hardware before a long run.
The synthetic benchmark measures training throughput, not predictive quality.

## Train the German and French pairs

```sh
for lang in deu eng fra; do
  file="${lang}_sentences_detailed.tsv.bz2"
  curl -fL "https://downloads.tatoeba.org/exports/per_language/$lang/$file" -o "$work/raw/$file"
done
curl -fL https://downloads.tatoeba.org/exports/links.tar.bz2 -o "$work/raw/links.tar.bz2"
python tools/lm_training/build_heldout.py --raw-dir "$work/raw" \
  --out-dir "$work/eval" --languages de fr

for lang in de fr; do
  python tools/lm_training/train_refined_lm.py --model-id "${lang}_en" --languages "$lang,en" \
    --raw-dir "$work/raw" --out-root "$work/runs" --eval-dir "$work/eval" \
    --device auto --precision auto --max-steps 6000 --eval-every 600 \
    --batch-size 32 --grad-accum 2 --seed 20261212 --quant-mode weight_only_down
done
```

The author split uses the same fixed seed across languages. The trainer excludes
the held-out sentences and the v2 regression cases, including all accepted
next-word completions. It also checks normalized text, four-word overlaps and
direct translation links before fitting the tokenizer. Two- and three-word
probes are matched inside longer sentences and synthetic examples too. Additional local exclusion
files can be passed via `--extra-eval-blocklist`. Standard sampling doubles the
weight of German long-word examples and increases French accent/apostrophe examples
by a factor of 1.4 in expectation.

Use `--pause-at 600` for a planned stop at an evaluation boundary. To continue,
repeat the original invocation with `--resume` in place of `--pause-at`. Copy the
whole run directory, tokenizer, raw inputs and evaluation files when moving hosts.
Use the same precision explicitly for cross-platform resumes. The checkpoint
retains the shuffle position, scheduler, optimizer and best weights. Device kernels
can produce different numerical results.

## Verify and package

All bilingual packs use 8,192 BPE tokens. The Android scorer expects finite logits
for **each** token (shape `[1, sequence_length, 8192]`). The original German preview
with a single output position is unsuitable. The refined export checks multiple
sequence lengths, compares the quantized model to PyTorch throughout each prompt,
and measures word-score error and prefix drift. It compares the log-probability
margin for each distinct typo and correction in the language's regression cases.
At least eight pairs, including six with a multi-token word, must be scored.
The 95th percentile of the absolute margin error must be at most 0.60 nats.
A preference of at least 1.8 nats must keep its direction. The mixed export compresses the
eight FFN down-projection weight matrices with per-column INT8 scales while keeping
their activation inputs in floating point.

```sh
python tools/lm_training/package_model.py --refined-run "$work/runs/de_en" --bundles-dir "$work/bundles"
# Repeat with fr_en. For each of the six archived pairs use its unaltered ZIP
python tools/lm_training/package_model.py --legacy-zip "$work/original/plektra_lm_es_en.zip" \
  --bundles-dir "$work/bundles"

mkdir -p "$work/check/de_en"
unzip "$work/bundles/plektra_lm_de_en.zip" -d "$work/check/de_en"
python tools/lm_training/evaluate_lm.py --languages de,en --eval-dir "$work/eval" \
  --onnx "$work/check/de_en/model_stateless_int8.onnx" \
  --tokenizer "$work/check/de_en/tokenizer.json" --out "$work/de-en-results.json"
```

For the other languages, download the corresponding three-letter ISO export
and use `build_heldout.py --languages es it nl pl pt ru`. Treat these later samples
as comparison data for archived models. Their original training split differs.
The scorer measures fixed candidate lists and reports next-word reachability and
timing by actual inference count. Plektra's dictionary search, user preferences
and correction vetoes also affect what users see.

For a list of the actual top-three predictions, including the eight additional
prompts each for Spanish, Italian, Dutch, Polish, Portuguese and Russian, run

```sh
python tools/lm_training/score_next_words.py "$work/check/de_en" --out "$work/next-de_en.json"
```

The report lists each prediction, rank and reachable target. A target counts as
reachable when the tokenizer contains it as a single word with a leading space.
The additional prompts are separate from the fixed v2 regression used to exclude
training examples. Treat them as diagnostic samples. Each report identifies
both prompt files, the model and the tokenizer by their SHA-256 digests.

When all eight archives and sidecars are available, verify the release in
[plektra-dict](https://github.com/pkb-rocks/plektra-dict) and copy its generated
catalog to `app/src/main/assets/common/model_catalog.json`. Then run the Android
contract test with the same files.

```sh
PLEKTRA_LM_BUNDLES_DIR="$work/bundles" ./gradlew :app:testStableDebugUnitTest \
  --tests '*.OnnxBundleContractTest'
```

For the historical R05a reference only, see the earlier DE/EN training scripts
`build_train_large.py`, `filter_translation_links.py`, `train_compact_tokenizer.py`
and `train_compact_30m.py`. Local asset injection via `-PPLEKTRA_BUNDLED_LM_DIR`
is intended for explicit integration tests. The release pipeline disables it.

The training report records the Git revision and SHA-256 hashes of the trainer,
training loop, device selection, exporter and packager. Start from a committed
checkout and use that revision to resume. A successful export creates
`summary.json`. Training-only runs and failed exports leave the last validated
summary in place and write the new training report to `training.json`.

A refined evaluation verifies the hashes of the regression file and each
held-out file against the exclusions recorded at training time. All compared
continuations, including typed words and distractors, are excluded. Results
for older models appear under `comparison_ppl` with `possible_training_overlap`
because the original author split did not reserve the same evaluation set.
