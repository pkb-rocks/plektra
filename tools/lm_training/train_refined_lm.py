#!/usr/bin/env python3
"""Train bilingual or mixed-language LMs on public Tatoeba exports and export stateless INT8 ONNX.

The fixed author split is shared with build_heldout.py. Only retained training sentences
and links take part in tokenizer training, upsampling and synthetic language switches.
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
import unicodedata
from pathlib import Path

import torch
from package_model import training_source
from sanitize_and_export_onnx import export_clean_int8, scan_file_for_leaks, sha256_file
from tokenizers import Tokenizer, decoders, models, pre_tokenizers, trainers
from torch.utils.data import DataLoader
from training_device import add_device_arguments, backend_name, select_device
from training_loop import PackedDataset, eval_ppl, fit
from transformers import (
    LlamaConfig,
    LlamaForCausalLM,
    PreTrainedTokenizerFast,
)

SPLIT_SEED = 20261212
SPACE_RE = re.compile(r"\s+")
NORM_RE = re.compile(r"[^\w\s]", re.UNICODE)
WORD_RE = re.compile(r"[^\W\d_]+(?:'[^\W\d_]+)?", re.UNICODE)

LANG_META: dict[str, dict[str, str]] = {
    "de": {"iso3": "deu", "name": "German", "native": "Deutsch"},
    "en": {"iso3": "eng", "name": "English", "native": "English"},
    "fr": {"iso3": "fra", "name": "French", "native": "Français"},
    "es": {"iso3": "spa", "name": "Spanish", "native": "Español"},
    "it": {"iso3": "ita", "name": "Italian", "native": "Italiano"},
    "pt": {"iso3": "por", "name": "Portuguese", "native": "Português"},
    "nl": {"iso3": "nld", "name": "Dutch", "native": "Nederlands"},
    "pl": {"iso3": "pol", "name": "Polish", "native": "Polski"},
    "ru": {"iso3": "rus", "name": "Russian", "native": "Русский"},
}

FR_ACCENT_CHARS = set("éèêëàâçôùûîïœæÉÈÊËÀÂÇÔÙÛÎÏŒÆ")


def normalize_text(s: str) -> str:
    return SPACE_RE.sub(" ", unicodedata.normalize("NFC", s)).strip()


def norm_key(s: str) -> str:
    return SPACE_RE.sub(" ", NORM_RE.sub("", s.lower())).strip()


def word_4grams(text: str) -> set[tuple[str, ...]]:
    toks = [w.casefold() for w in WORD_RE.findall(text)]
    if len(toks) < 4:
        return set()
    return {tuple(toks[i : i + 4]) for i in range(len(toks) - 3)}


def assign_author_bucket(author: str, seed: int = SPLIT_SEED) -> str:
    digest = hashlib.sha256(f"{seed}:{author}".encode("utf-8")).digest()
    b = int.from_bytes(digest[:4], "big") % 100
    if b < 80:
        return "train"
    if b < 87:
        return "dev"
    if b < 94:
        return "val"
    return "eval_public"


def matches_excluded_phrase(text: str, excluded: set[tuple[str, ...]]) -> bool:
    words = [w.casefold() for w in WORD_RE.findall(text)]
    for i in range(len(words) - 1):
        for size in (2, 3, 4):
            if i + size <= len(words) and tuple(words[i:i + size]) in excluded:
                return True
    return False


def load_external_blocklists(extra_eval_files: list[Path]) -> tuple[
    set[str], set[str], set[tuple[str, ...]], set[int], list[str]
]:
    hashes: list[str] = []
    authors: set[str] = set()
    norms: set[str] = set()
    phrases: set[tuple[str, ...]] = set()
    sids: set[int] = set()
    for p in extra_eval_files:
        data = p.read_bytes()
        if not data.strip():
            raise ValueError(f"Missing or empty exclusion file: {p.name}")
        hashes.append(hashlib.sha256(data).hexdigest())
        for line in data.decode("utf-8").splitlines():
            if not line.strip():
                continue
            row = json.loads(line)
            if "author" in row and row["author"]:
                authors.add(str(row["author"]))
            gid = row.get("group_id", "")
            if gid.startswith("tatoeba_user:"):
                authors.add(gid.split(":", 1)[1])
            if "sid" in row and isinstance(row["sid"], int):
                sids.add(row["sid"])
            for field in ("text", "context"):
                val = row.get(field)
                if val:
                    norms.add(norm_key(val))
                    phrases.update(word_4grams(val))
            answers = set(row.get("acceptable_targets", []))
            if row.get("task") == "rerank":
                answers.update([row["gold"], row["typed"], *row["distractors"]])
            elif "gold" in row:
                answers.add(row["gold"])
            for target in answers:
                full = f"{row['context']} {target}"
                norms.add(norm_key(full))
                # Even a two-word probe can occur inside a longer training sentence.
                words = tuple(w.casefold() for w in WORD_RE.findall(full))
                if len(words) in (2, 3):
                    phrases.add(words)
                else:
                    phrases.update(word_4grams(full))
    return authors, norms, phrases, sids, hashes


def load_links_graph(links_tar_bz2: Path, eval_sids: set[int], train_sids: set[int]) -> tuple[set[int], list[tuple[int, int]]]:
    """
    Single pass over links.tar.bz2:
    - Collects all 1-hop neighbors of eval_sids (to block from train).
    - Collects strictly train-to-train translation links (for code-switching augmentation).
    """
    blocked: set[int] = set(eval_sids)
    train_edges: list[tuple[int, int]] = []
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
            elif a in train_sids and b in train_sids:
                train_edges.append((a, b))
    return blocked, train_edges


def parse_tatoeba_full(bz2_path: Path, lang_code: str) -> list[dict]:
    rows: list[dict] = []
    with bz2.open(bz2_path, "rt", encoding="utf-8", errors="replace") as f:
        for line in f:
            parts = line.rstrip("\n").split("\t")
            if len(parts) < 4:
                continue
            if parts[1] != LANG_META[lang_code]["iso3"]:
                raise ValueError(f"Unexpected language column in {bz2_path.name}")
            sid_str, _, text, author = parts[0], parts[1], parts[2], parts[3]
            if not sid_str.isdigit():
                continue
            author_clean = author.strip()
            if not author_clean or author_clean == r"\N":
                continue
            txt = normalize_text(text)
            if len(txt) < 10 or len(txt) > 260 or any(ord(c) < 32 for c in txt):
                continue
            if "http://" in txt or "https://" in txt or "www." in txt:
                continue
            n_words = len(txt.split())
            if n_words < 3 or n_words > 45:
                continue
            rows.append({
                "sid": int(sid_str),
                "lang": lang_code,
                "author": author_clean,
                "text": txt,
                "bucket": assign_author_bucket(author_clean),
            })
    return rows


def has_long_compound(text: str, min_len: int = 13) -> bool:
    for w in text.split():
        clean = w.strip(".,!?;:\"'()[]-")
        if len(clean) >= min_len and clean.isalpha():
            return True
    return False


def has_fr_accents_and_apostrophe(text: str) -> bool:
    return ("'" in text or "’" in text) and any(c in FR_ACCENT_CHARS for c in text)


def synthesize_train_codeswitch(
    by_lang_train: dict[str, list[dict]],
    train_edges: list[tuple[int, int]],
    langs: list[str],
    target_ratio: float,
    seed: int,
) -> list[str]:
    """
    Deterministically synthesize clean bilingual/multilingual code-switched training sequences
    STRICTLY from the already leakage-filtered train split + train-only Tatoeba translation links.
    Three complementary mechanisms:
    1. Topic-coherent linked bilingual turns (A + B without <|eos|>, using train-only links.tar.bz2)
    2. Clause-level bilingual splices (first clause of langA + second clause of langB at comma/conjunction)
    3. Conversational opener/tag switches (short train-split EN opener + train-split target sentence,
       and vice versa) + high-PMI train-only aligned lexical swaps.
    """
    if target_ratio <= 0.0 or len(langs) < 2:
        return []

    rng = random.Random(seed + 777)
    total_base = sum(len(v) for v in by_lang_train.values())
    n_goal = int(total_base * target_ratio)
    if n_goal <= 0:
        return []

    sid_to_row: dict[int, dict] = {}
    for rows in by_lang_train.values():
        for r in rows:
            sid_to_row[r["sid"]] = r

    # 1. Cross-lingual linked train pairs (topic-coherent!)
    linked_pairs: list[tuple[dict, dict]] = []
    seen_pairs: set[tuple[int, int]] = set()
    for a, b in train_edges:
        ra = sid_to_row.get(a)
        rb = sid_to_row.get(b)
        if ra is None or rb is None or ra["lang"] == rb["lang"]:
            continue
        key = (min(a, b), max(a, b))
        if key in seen_pairs:
            continue
        seen_pairs.add(key)
        linked_pairs.append((ra, rb))
    rng.shuffle(linked_pairs)

    synth: list[str] = []

    # Part 1 (~30% of CS): Topic-coherent bilingual turns & mixed-direction continuations
    n_turns = int(n_goal * 0.30)
    for i in range(min(n_turns, len(linked_pairs) * 2)):
        ra, rb = linked_pairs[i % len(linked_pairs)]
        if i % 2 == 0:
            synth.append(f"{ra['text']} {rb['text']}")
        else:
            synth.append(f"{rb['text']} {ra['text']}")
    # Supplement with random cross-lingual turns if fewer linked pairs
    while len(synth) < n_turns:
        l1, l2 = rng.sample(langs, 2)
        r1 = rng.choice(by_lang_train[l1])
        r2 = rng.choice(by_lang_train[l2])
        synth.append(f"{r1['text']} {r2['text']}")

    # Part 2 (~20% of CS): Clause-level bilingual switches at comma boundaries
    n_clause = int(n_goal * 0.20)
    clauses_head: dict[str, list[str]] = collections.defaultdict(list)
    clauses_tail: dict[str, list[str]] = collections.defaultdict(list)
    for l, rows in by_lang_train.items():
        for r in rows:
            t = r["text"]
            if ", " in t:
                left, right = t.split(", ", 1)
                if 2 <= len(left.split()) <= 8 and 3 <= len(right.split()) <= 12:
                    clauses_head[l].append(left)
                    clauses_tail[l].append(right)
    for _ in range(n_clause):
        l1, l2 = rng.sample(langs, 2)
        if clauses_head[l1] and clauses_tail[l2]:
            h = rng.choice(clauses_head[l1])
            tl = rng.choice(clauses_tail[l2])
            synth.append(f"{h}, {tl}")

    # Part 3 (~20% of CS): Short train-split conversational opener + other-language sentence
    # Extract short 1-3 word openers strictly from train-split sentences ending in ","
    n_opener = int(n_goal * 0.20)
    openers_by_lang: dict[str, list[str]] = collections.defaultdict(list)
    for l, rows in by_lang_train.items():
        seen_op: set[str] = set()
        for r in rows:
            t = r["text"]
            if ", " in t:
                op = t.split(", ", 1)[0].strip()
                wc = len(op.split())
                if 1 <= wc <= 3 and 2 <= len(op) <= 22 and op not in seen_op:
                    seen_op.add(op)
                    openers_by_lang[l].append(op)
                    if len(openers_by_lang[l]) >= 1500:
                        break
    for _ in range(max(0, n_opener)):
        l1, l2 = rng.sample(langs, 2)
        if openers_by_lang[l1] and by_lang_train[l2]:
            op = rng.choice(openers_by_lang[l1])
            sent = rng.choice(by_lang_train[l2])["text"]
            synth.append(f"{op}, {sent}")

    # Part 4 (~25% of CS): Intra-sentential lexical code-switching via train-only Tatoeba link Dice alignment!
    # Purely statistical from clean train-only linked pairs (zero hardcoded test words, zero eval leakage).
    n_lex = max(0, n_goal - len(synth))
    if n_lex > 0 and "en" in by_lang_train and linked_pairs:
        lex_maps: dict[tuple[str, str], dict[str, str]] = {}
        for other_l in langs:
            if other_l == "en":
                continue
            pair_sub = [
                (ra, rb) if ra["lang"] == other_l else (rb, ra)
                for (ra, rb) in linked_pairs
                if {ra["lang"], rb["lang"]} == {other_l, "en"}
            ]
            if len(pair_sub) < 500:
                continue
            cnt_t: collections.Counter[str] = collections.Counter()
            cnt_e: collections.Counter[str] = collections.Counter()
            cnt_te: collections.Counter[tuple[str, str]] = collections.Counter()
            for rt, re_row in pair_sub[:120_000]:
                wt = {w.lower() for w in WORD_RE.findall(rt["text"]) if len(w) >= 4}
                we = {w.lower() for w in WORD_RE.findall(re_row["text"]) if len(w) >= 4}
                for w in wt:
                    cnt_t[w] += 1
                for w in we:
                    cnt_e[w] += 1
                for a in wt:
                    for b in we:
                        if a != b:
                            cnt_te[(a, b)] += 1
            t_to_e: dict[str, str] = {}
            e_to_t: dict[str, str] = {}
            best_t: dict[str, tuple[float, str]] = {}
            best_e: dict[str, tuple[float, str]] = {}
            for (wt, we), c in cnt_te.items():
                if c < 15:
                    continue
                dice = (2.0 * c) / (cnt_t[wt] + cnt_e[we])
                if dice >= 0.42:
                    if wt not in best_t or (dice, we) > best_t[wt]:
                        best_t[wt] = (dice, we)
                    if we not in best_e or (dice, wt) > best_e[we]:
                        best_e[we] = (dice, wt)
            # Keep only mutual best 1-to-1 alignments for high precision
            for wt, (d1, we) in best_t.items():
                if we in best_e and best_e[we][1] == wt:
                    t_to_e[wt] = we
                    e_to_t[we] = wt
            lex_maps[(other_l, "en")] = t_to_e
            lex_maps[("en", other_l)] = e_to_t
            print(f"  [codeswitch-lex] Learned {len(t_to_e)} mutual train-only {other_l}<->en word alignments", flush=True)

        non_en_langs = [l for l in langs if l != "en" and (l, "en") in lex_maps and lex_maps[(l, "en")]]
        if non_en_langs:
            attempts = 0
            added_lex = 0
            max_attempts = n_lex * 6
            while added_lex < n_lex and attempts < max_attempts:
                attempts += 1
                other_l = rng.choice(non_en_langs)
                # 75% EN word inserted into target-language sentence, 25% target word into EN sentence
                if rng.random() < 0.75:
                    src_l, dst_l = other_l, "en"
                else:
                    src_l, dst_l = "en", other_l
                lmap = lex_maps[(src_l, dst_l)]
                sent = rng.choice(by_lang_train[src_l])["text"]
                matches = list(WORD_RE.finditer(sent))
                cand_m = [m for m in matches if m.group(0).lower() in lmap]
                if not cand_m:
                    continue
                m = rng.choice(cand_m)
                orig = m.group(0)
                repl = lmap[orig.lower()]
                if orig[0].isupper():
                    repl = repl[0].upper() + repl[1:]
                swapped = sent[: m.start()] + repl + sent[m.end() :]
                synth.append(swapped)
                added_lex += 1

    rng.shuffle(synth)
    return synth


def train_kotlin_bpe_tokenizer(train_texts: list[str], out_dir: Path, vocab_size: int = 8192) -> Path:
    """Train byte-level BPE with Kotlin ByteLevelBpeTokenizer.kt-native special tokens."""
    out_dir.mkdir(parents=True, exist_ok=True)
    special_tokens = ["<|eos|>", "<|pad|>", "<|unk|>"]
    tok = Tokenizer(models.BPE(unk_token="<|unk|>"))
    tok.pre_tokenizer = pre_tokenizers.ByteLevel(add_prefix_space=False)
    tok.decoder = decoders.ByteLevel()
    trainer = trainers.BpeTrainer(
        vocab_size=vocab_size,
        min_frequency=2,
        special_tokens=special_tokens,
        initial_alphabet=pre_tokenizers.ByteLevel.alphabet(),
    )
    tok.train_from_iterator(train_texts, trainer=trainer)
    tok_json = out_dir / "tokenizer.json"
    tok.save(str(tok_json))

    fast = PreTrainedTokenizerFast(
        tokenizer_object=tok,
        bos_token="<|eos|>",
        eos_token="<|eos|>",
        pad_token="<|pad|>",
        unk_token="<|unk|>",
    )
    fast.save_pretrained(out_dir)

    # Verify zero local path leaks in tokenizer.json
    if scan_file_for_leaks(tok_json):
        raise ValueError("tokenizer.json contains local paths")
    return tok_json


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--model-id", required=True, help="e.g. de_en, fr_en, de_en_fr, es_en, ru_en")
    ap.add_argument("--languages", required=True, help="Comma-separated ISO-639-1 list, e.g. de,en or de,en,fr")
    ap.add_argument("--raw-dir", type=Path, required=True)
    ap.add_argument("--out-root", type=Path, required=True)
    ap.add_argument("--resume", action="store_true")
    ap.add_argument("--pause-at", type=int)
    ap.add_argument("--train-only", action="store_true")
    add_device_arguments(ap)
    ap.add_argument("--eval-dir", type=Path, required=True, help="Held-out files from build_heldout.py")
    ap.add_argument("--extra-eval-blocklist", type=Path, nargs="+", default=[])
    ap.add_argument("--vocab-size", type=int, default=8192)
    ap.add_argument("--max-docs-per-lang", type=int, default=650_000)
    ap.add_argument("--compound-upsample", type=float, default=2.0)
    ap.add_argument("--fr-diacritic-upsample", type=float, default=1.4)
    ap.add_argument("--codeswitch-ratio", type=float, default=0.14)
    ap.add_argument("--batch-size", type=int, default=32)
    ap.add_argument("--grad-accum", type=int, default=2)
    ap.add_argument("--max-steps", type=int, default=6000)
    ap.add_argument("--eval-every", type=int, default=600)
    ap.add_argument("--lr", type=float, default=6e-4)
    ap.add_argument("--seed", type=int, default=20261212)
    ap.add_argument("--quant-mode", choices=["matmul_nolmhead", "weight_only_down", "embed_and_lmhead_fp32"], default="weight_only_down")
    args = ap.parse_args()

    langs = [x.strip().lower() for x in args.languages.split(",") if x.strip()]
    if len(set(langs)) != len(langs) or len(langs) < 2 or "en" not in langs or not set(langs) <= LANG_META.keys():
        ap.error("Select English and at least one other supported language, each once")
    if not re.fullmatch(r"[a-z0-9][a-z0-9_-]{0,47}", args.model_id):
        ap.error("Invalid model ID")
    if min(args.max_steps, args.eval_every, args.max_docs_per_lang, args.batch_size, args.grad_accum) < 1:
        ap.error("Step counts, document counts and batch sizes must be positive")
    if not (0 < args.lr < 1 and 0 <= args.codeswitch_ratio <= 1 and 1 <= args.compound_upsample <= 4
            and 1 <= args.fr_diacritic_upsample <= 2 and args.vocab_size >= 259):
        ap.error("Invalid learning rate, vocabulary or sampling settings")
    if args.pause_at is not None and not (0 < args.pause_at < args.max_steps and args.pause_at % args.eval_every == 0):
        ap.error("--pause-at must be an evaluation boundary before --max-steps")
    source = training_source(Path(__file__).name)
    device, dtype = select_device(args.device, args.precision)
    run_dir = args.out_root / args.model_id
    if args.resume != (run_dir / "resume.pt").is_file():
        ap.error("A matching checkpoint is required for --resume. Use a fresh directory for a new run.")
    run_dir.mkdir(parents=True, exist_ok=True)

    print(f"[{args.model_id}] Languages={langs}, vocab={args.vocab_size}, max_steps={args.max_steps}", flush=True)
    excluded = [Path(__file__).with_name("plektra_public_regression_v2.jsonl")]
    excluded.extend(args.eval_dir / f"tatoeba_heldout_{lang}_en.jsonl" for lang in langs if lang != "en")
    excluded.extend(args.extra_eval_blocklist)
    ext_authors, ext_norms, ext_phrases, ext_sids, exclusion_hashes = load_external_blocklists(excluded)
    print(f"[{args.model_id}] External blocklist: authors={len(ext_authors)}, norms={len(ext_norms)}, phrases={len(ext_phrases)}", flush=True)

    # Parse full Tatoeba files
    raw_by_lang: dict[str, list[dict]] = {}
    for l in langs:
        iso3 = LANG_META[l]["iso3"]
        bz2_path = args.raw_dir / f"{iso3}_sentences_detailed.tsv.bz2"
        raw_by_lang[l] = parse_tatoeba_full(bz2_path, l)
        print(f"[{args.model_id}] Parsed {l} ({iso3}): {len(raw_by_lang[l]):,} valid rows", flush=True)

    # Split into train / dev / val strictly by deterministic author bucket, excluding external eval blocklist
    rng = random.Random(args.seed)
    dev_rows: list[dict] = []
    val_rows: list[dict] = []
    train_candidates: dict[str, list[dict]] = {l: [] for l in langs}

    for l in langs:
        l_dev = [r for r in raw_by_lang[l] if r["bucket"] == "dev" and r["author"] not in ext_authors and norm_key(r["text"]) not in ext_norms]
        l_val = [r for r in raw_by_lang[l] if r["bucket"] == "val" and r["author"] not in ext_authors and norm_key(r["text"]) not in ext_norms]
        rng.shuffle(l_dev)
        rng.shuffle(l_val)
        dev_rows.extend(l_dev[:350])
        val_rows.extend(l_val[:450])
        for r in raw_by_lang[l]:
            if r["bucket"] == "train" and r["author"] not in ext_authors:
                train_candidates[l].append(r)

    eval_sids = ext_sids | {r["sid"] for r in dev_rows + val_rows}
    eval_authors = ext_authors | {r["author"] for r in dev_rows + val_rows}
    eval_norms = set(ext_norms) | {norm_key(r["text"]) for r in dev_rows + val_rows}
    eval_phrases = set(ext_phrases)
    for r in dev_rows + val_rows:
        eval_phrases.update(word_4grams(r["text"]))

    train_sids_all = {r["sid"] for rows in train_candidates.values() for r in rows}
    print(f"[{args.model_id}] Scanning Tatoeba links.tar.bz2 for 1-hop eval blocking & train pairs...", flush=True)
    blocked_sids, train_edges = load_links_graph(args.raw_dir / "links.tar.bz2", eval_sids, train_sids_all)

    # Filter train strictly against blocked_sids, eval_authors, eval_norms, eval_phrases, and deduplicate globally
    by_lang_clean: dict[str, list[dict]] = {}
    seen_train_norms: set[str] = set()
    dropped_counts: dict[str, int] = {}

    for l in langs:
        kept = []
        dropped = 0
        rows = train_candidates[l]
        rng.shuffle(rows)
        for r in rows:
            nk = norm_key(r["text"])
            if (
                r["sid"] in blocked_sids
                or r["author"] in eval_authors
                or nk in eval_norms
                or nk in seen_train_norms
                or matches_excluded_phrase(r["text"], eval_phrases)
            ):
                dropped += 1
                continue
            seen_train_norms.add(nk)
            kept.append(r)
        by_lang_clean[l] = kept
        dropped_counts[l] = dropped

    # Balance across languages so no single language drowns out smaller ones (especially EN vs target)
    non_en_counts = [len(by_lang_clean[l]) for l in langs if l != "en"]
    ref_cap = min(args.max_docs_per_lang, max(non_en_counts) if non_en_counts else args.max_docs_per_lang)
    for l in langs:
        cap = min(args.max_docs_per_lang, int(ref_cap * 1.15)) if l == "en" else args.max_docs_per_lang
        by_lang_clean[l] = by_lang_clean[l][:cap]

    # Targeted upsampling strictly within clean train split
    train_texts: list[str] = []
    tok_train_texts: list[str] = []
    upsampled_counts: dict[str, int] = {}

    for l in langs:
        rows = by_lang_clean[l]
        extra = 0
        for r in rows:
            txt = r["text"]
            train_texts.append(txt)
            tok_train_texts.append(txt)
            if l in ("de", "nl") and args.compound_upsample > 1.0 and has_long_compound(txt):
                prob = args.compound_upsample - 1.0
                while prob > 0:
                    if prob >= 1.0 or rng.random() < prob:
                        train_texts.append(txt)
                        tok_train_texts.append(txt)
                        extra += 1
                    prob -= 1.0
            elif l == "fr" and args.fr_diacritic_upsample > 1.0 and has_fr_accents_and_apostrophe(txt):
                prob = args.fr_diacritic_upsample - 1.0
                if rng.random() < prob:
                    train_texts.append(txt)
                    tok_train_texts.append(txt)
                    extra += 1
        upsampled_counts[l] = extra

    # Filter train_edges to only surviving clean train SIDs
    clean_train_sids = {r["sid"] for rows in by_lang_clean.values() for r in rows}
    clean_edges = [(a, b) for (a, b) in train_edges if a in clean_train_sids and b in clean_train_sids]

    if any(not rows for rows in by_lang_clean.values()):
        raise ValueError("One of the requested languages has no training sentences after filtering")
    del train_edges, train_candidates, raw_by_lang, train_sids_all, clean_train_sids, seen_train_norms
    cs_texts = synthesize_train_codeswitch(by_lang_clean, clean_edges, langs, args.codeswitch_ratio, args.seed)
    cs_texts = [text for text in cs_texts
                if norm_key(text) not in eval_norms and not matches_excluded_phrase(text, eval_phrases)]
    train_texts.extend(cs_texts)
    rng.shuffle(train_texts)

    data_stats = {
        "model_id": args.model_id,
        "languages": langs,
        "vocab_size": args.vocab_size,
        "split_seed": SPLIT_SEED,
        "clean_train_docs_by_lang": {l: len(by_lang_clean[l]) for l in langs},
        "dropped_leakage_by_lang": dropped_counts,
        "upsampled_target_docs": upsampled_counts,
        "clean_train_translation_edges": len(clean_edges),
        "codeswitch_synth_docs": len(cs_texts),
        "total_train_docs": len(train_texts),
        "dev_docs": len(dev_rows),
        "val_docs": len(val_rows),
    }
    print(f"[{args.model_id}] Data stats: {json.dumps(data_stats)}", flush=True)

    # Train Kotlin-compatible tokenizer strictly on train split
    tok_dir = run_dir / "tokenizer"
    tok_json = tok_dir / "tokenizer.json"
    if not args.resume:
        print(f"[{args.model_id}] Training {args.vocab_size}-vocab byte-level BPE tokenizer...", flush=True)
        train_kotlin_bpe_tokenizer(tok_train_texts, tok_dir, vocab_size=args.vocab_size)
    del by_lang_clean, clean_edges, tok_train_texts, cs_texts, rows, kept
    digest = hashlib.sha256()
    for text in train_texts:
        digest.update((text + "\n").encode())
    raw_files = [args.raw_dir / f"{LANG_META[lang]['iso3']}_sentences_detailed.tsv.bz2" for lang in langs]
    raw_files.append(args.raw_dir / "links.tar.bz2")
    run_spec = {
        "source": source, "precision": str(dtype),
        "version": 1, "languages": langs, "seed": args.seed, "max_steps": args.max_steps,
        "max_docs": args.max_docs_per_lang, "lr": args.lr, "batch_size": args.batch_size,
        "grad_accum": args.grad_accum, "eval_every": args.eval_every, "vocab_size": args.vocab_size,
        "codeswitch_ratio": args.codeswitch_ratio, "compound_upsample": args.compound_upsample,
        "fr_diacritic_upsample": args.fr_diacritic_upsample,
        "inputs": {f.name: sha256_file(f) for f in raw_files},
        "eval_exclusions": exclusion_hashes,
        "exclusion_version": 2,
        "train_texts_sha256": digest.hexdigest(), "tokenizer_sha256": sha256_file(tok_json),
    }
    tokenizer = PreTrainedTokenizerFast.from_pretrained(tok_dir)

    if len(tokenizer) != args.vocab_size:
        raise ValueError("The training split could not populate the requested vocabulary")
    random.seed(args.seed)
    torch.manual_seed(args.seed)

    train_ds = PackedDataset(train_texts, tokenizer, seq_len=128)
    del train_texts
    dev_ds = PackedDataset([r["text"] for r in dev_rows], tokenizer, seq_len=128)
    val_ds_by_lang = {
        l: PackedDataset([r["text"] for r in val_rows if r["lang"] == l], tokenizer, seq_len=128)
        for l in langs
    }

    g = torch.Generator().manual_seed(args.seed)
    train_loader = DataLoader(train_ds, batch_size=args.batch_size, shuffle=True, drop_last=True, generator=g)
    dev_loader = DataLoader(dev_ds, batch_size=args.batch_size, shuffle=False)
    val_loaders = {l: DataLoader(ds, batch_size=args.batch_size, shuffle=False) for l, ds in val_ds_by_lang.items()}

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
    tokens_per_step = args.batch_size * args.grad_accum * 128
    print(
        f"[{args.model_id}] Training {n_params/1e6:.2f}M Llama on {backend_name(device)} ({dtype}) | "
        f"train_blocks={len(train_ds):,} ({train_ds.total_tokens:,} tok), "
        f"steps={args.max_steps} ({args.max_steps * tokens_per_step:,} tok total)",
        flush=True,
    )

    trained = fit(model, tokenizer, train_loader, dev_loader, device, args, run_dir, run_spec,
                  label=args.model_id, grad_accum=args.grad_accum, warmup=0.05, betas=(0.9, 0.95))
    if trained is None:
        return
    best_ckpt, history, best_dev_ppl, train_s = trained
    val_ppls = {f"val_ppl_{l}": round(eval_ppl(model, val_loaders[l], device), 3) for l in langs}
    del model
    if device.type == "mps":
        torch.mps.empty_cache()
    elif device.type == "cuda":
        torch.cuda.empty_cache()
    summary = {
        "run": run_spec, "data": data_stats, "history": history, "backend": backend_name(device),
        "precision": str(dtype), "torch": str(torch.__version__), "train_seconds": train_s,
        "best_dev_ppl": best_dev_ppl, "validation": val_ppls,
    }
    summary_path = run_dir / "summary.json"
    (run_dir / "training.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    if args.train_only:
        return

    print(f"[{args.model_id}] Best val PPLs: {val_ppls}. Exporting sanitized INT8 ONNX...", flush=True)

    # Use up to 100 prefixes from validation sentences in the requested languages.
    parity_prompts: list[str] = []
    per_lang_p = max(25, 100 // len(langs))
    for l in langs:
        l_texts = [r["text"] for r in val_rows if r["lang"] == l]
        for t in l_texts[:per_lang_p]:
            words = t.split()
            if len(words) >= 4:
                parity_prompts.append(" ".join(words[: max(3, len(words) // 2)]))
    parity_prompts = parity_prompts[:100]

    onnx_out = run_dir / "onnx_export" / "model_stateless_int8.onnx"
    export_res = export_clean_int8(
        ckpt_dir=best_ckpt,
        out_onnx=onnx_out,
        quant_mode=args.quant_mode,
        parity_prompts=parity_prompts, languages=langs,
    )

    metrics = {
        "num_params": n_params,
        "num_params_m": round(n_params / 1e6, 2),
        "tokens_trained": args.max_steps * tokens_per_step,
        "train_seconds": round(train_s, 1),
        "best_dev_ppl": round(best_dev_ppl, 3),
        **val_ppls,
        "onnx_parity": export_res["parity"],
        "onnx_sha256": export_res["contract"]["sha256"],
        "quantization": args.quant_mode,
        "onnx_contract_valid": export_res["contract"]["all_seq_shapes_valid"],
        "onnx_leak_count": export_res["contract"]["leak_count"],
        "onnx_size_mib": export_res["contract"]["size_mib"],
    }

    summary["metrics"] = metrics
    staged = summary_path.with_suffix(".tmp")
    staged.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    staged.replace(summary_path)
    print(json.dumps(metrics), flush=True)


if __name__ == "__main__":
    main()
