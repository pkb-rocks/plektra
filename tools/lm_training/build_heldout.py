"""Sample held-out texts from a deterministic author split of public Tatoeba exports."""
import argparse
import bz2
import hashlib
import json
import random
import re
import unicodedata
from pathlib import Path

SPLIT_SEED = 20261212
SPACE_RE = re.compile(r"\s+")
NORM_RE = re.compile(r"[^\w\s]", re.UNICODE)

LANG_ISO3 = {
    "de": "deu",
    "fr": "fra",
    "es": "spa",
    "it": "ita",
    "pt": "por",
    "nl": "nld",
    "pl": "pol",
    "ru": "rus",
    "en": "eng",
}

FR_ACCENT_CHARS = set("éèêëàâçôùûîïœæÉÈÊËÀÂÇÔÙÛÎÏŒÆ")


def normalize_text(s: str) -> str:
    return SPACE_RE.sub(" ", unicodedata.normalize("NFC", s)).strip()


def norm_key(s: str) -> str:
    return SPACE_RE.sub(" ", NORM_RE.sub("", s.lower())).strip()


def assign_author_bucket(author: str, seed: int = SPLIT_SEED) -> str:
    """Deterministic cross-language author split: 80% train, 7% dev, 7% val, 6% eval_public."""
    digest = hashlib.sha256(f"{seed}:{author}".encode("utf-8")).digest()
    b = int.from_bytes(digest[:4], "big") % 100
    if b < 80:
        return "train"
    if b < 87:
        return "dev"
    if b < 94:
        return "val"
    return "eval_public"


def load_eval_blocklist(paths: list[Path]) -> tuple[set[str], set[str]]:
    """Exclude authors and normalized texts in additional local evaluation sets."""
    authors: set[str] = set()
    norms: set[str] = set()
    for p in paths:
        with p.open("r", encoding="utf-8") as f:
            for line in f:
                if not line.strip():
                    continue
                row = json.loads(line)
                gid = row.get("group_id", "")
                if gid.startswith("tatoeba_user:"):
                    authors.add(gid.split(":", 1)[1])
                norms.add(norm_key(row.get("text", "")))
    return authors, norms


def parse_eval_bucket_rows(raw_dir: Path, iso3: str, lang: str, pbv2_authors: set[str], pbv2_norms: set[str]) -> list[dict]:
    bz2_path = raw_dir / f"{iso3}_sentences_detailed.tsv.bz2"
    rows: list[dict] = []
    seen_norms: set[str] = set()
    with bz2.open(bz2_path, "rt", encoding="utf-8", errors="replace") as f:
        for line in f:
            parts = line.rstrip("\n").split("\t")
            if len(parts) < 4:
                continue
            if parts[1] != iso3:
                raise ValueError(f"Unexpected language column in {bz2_path.name}")
            sid_str, _, raw_text, author = parts[0], parts[1], parts[2], parts[3]
            if not sid_str.isdigit():
                continue
            author_clean = author.strip()
            if not author_clean or author_clean == r"\N":
                continue
            if assign_author_bucket(author_clean) != "eval_public":
                continue
            if author_clean in pbv2_authors:
                continue
            txt = normalize_text(raw_text)
            if len(txt) < 12 or len(txt) > 240 or any(ord(c) < 32 for c in txt):
                continue
            if "http://" in txt or "https://" in txt or "www." in txt:
                continue
            words = txt.split()
            if len(words) < 4 or len(words) > 40:
                continue
            nk = norm_key(txt)
            if not nk or nk in seen_norms or nk in pbv2_norms:
                continue
            seen_norms.add(nk)
            rows.append({
                "sid": int(sid_str),
                "lang": lang,
                "author": author_clean,
                "text": txt,
                "source": "tatoeba_cc_by_2_0_fr",
                "license": "CC BY 2.0 FR",
            })
    return rows


def build_tatoeba_heldout_sets(raw_dir, out_dir, languages, blocklist) -> dict:
    pbv2_authors, pbv2_norms = load_eval_blocklist(blocklist)

    # Parse EN eval_public once
    en_all = parse_eval_bucket_rows(raw_dir, "eng", "en", pbv2_authors, pbv2_norms)
    random.Random(SPLIT_SEED).shuffle(en_all)
    en_sample = en_all[:400]

    stats = {}
    for lang in languages:
        iso3 = LANG_ISO3[lang]
        t_all = parse_eval_bucket_rows(raw_dir, iso3, lang, pbv2_authors, pbv2_norms)
        random.Random(f"{SPLIT_SEED}:{lang}").shuffle(t_all)

        selected: list[dict] = []
        used_sids: set[int] = set()

        # General target stratum (up to 400)
        for r in t_all:
            if len(selected) >= 400:
                break
            rec = dict(r, stratum=f"tatoeba_{lang}_general")
            selected.append(rec)
            used_sids.add(r["sid"])

        # Dedicated German long-compound stratum (>=14-char alphabetic word)
        extra_count = 0
        if lang == "de":
            for r in t_all:
                if r["sid"] in used_sids:
                    continue
                if any(len(w.strip(".,!?;:\"'()[]-")) >= 14 and w.strip(".,!?;:\"'()[]-").isalpha() for w in r["text"].split()):
                    selected.append(dict(r, stratum="tatoeba_de_long_compounds"))
                    used_sids.add(r["sid"])
                    extra_count += 1
                    if extra_count >= 200:
                        break
        elif lang == "fr":
            for r in t_all:
                if r["sid"] in used_sids:
                    continue
                has_acc = any(c in FR_ACCENT_CHARS for c in r["text"])
                has_apo = ("'" in r["text"] or "’" in r["text"])
                if has_acc and has_apo:
                    selected.append(dict(r, stratum="tatoeba_fr_accents_apostrophes"))
                    used_sids.add(r["sid"])
                    extra_count += 1
                    if extra_count >= 200:
                        break

        # Add up to 300 EN docs (deduplicated by author against target selected)
        t_authors = {r["author"] for r in selected}
        en_added = 0
        for r in en_sample:
            if r["author"] in t_authors:
                continue
            selected.append(dict(r, stratum="tatoeba_en_general"))
            en_added += 1
            if en_added >= 300:
                break

        out_path = out_dir / f"tatoeba_heldout_{lang}_en.jsonl"
        with out_path.open("w", encoding="utf-8") as f:
            for rec in selected:
                f.write(json.dumps(rec, ensure_ascii=False) + "\n")

        strata_counts: dict[str, int] = {}
        for rec in selected:
            strata_counts[rec["stratum"]] = strata_counts.get(rec["stratum"], 0) + 1
        stats[f"{lang}_en"] = {
            "path": str(out_path),
            "total_docs": len(selected),
            "strata": strata_counts,
            "unique_authors": len({r["author"] for r in selected}),
        }
    return stats


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--raw-dir", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--languages", nargs="+", choices=sorted(set(LANG_ISO3) - {"en"}), default=["de", "fr"])
    parser.add_argument("--exclude", type=Path, nargs="*", default=[])
    args = parser.parse_args()
    args.out_dir.mkdir(exist_ok=True, parents=True)
    print(json.dumps(build_tatoeba_heldout_sets(args.raw_dir, args.out_dir, args.languages, args.exclude), indent=2))
