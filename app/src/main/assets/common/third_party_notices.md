# Open source notices

## Android Open Source Project LatinIME

Plektra's full virtual keyboard mode uses AOSP LatinIME as a reference for keyboard geometry and includes AOSP-derived keyboard visual assets.

- Project: Android Open Source Project, LatinIME (`platform/packages/inputmethods/LatinIME`)
- Source repository: https://android.googlesource.com/platform/packages/inputmethods/LatinIME
- Pinned source revision used as reference: `127336e9f29d69607eab55982324b210279ae8c5`
- License: Apache License, Version 2.0

The Apache License, Version 2.0 text is included in `assets/common/licenses/Apache-2.0.txt` and in the repository under `third_party/licenses/Apache-2.0.txt`.

Plektra does not import AOSP dictionaries.

## Google Material Symbols / Material Icons

Plektra uses icon artwork from Google Material Symbols / Material Icons for parts of the app UI and keyboard chrome.

- Project: Material Symbols / Material Icons
- Project page: https://fonts.google.com/icons
- Source repository: https://github.com/google/material-design-icons
- License: Apache License, Version 2.0

The Apache License, Version 2.0 text is included in `assets/common/licenses/Apache-2.0.txt` and in the repository under `third_party/licenses/Apache-2.0.txt`.

## OpenGameArt Typing Sounds

Plektra includes short typing sound samples derived from CC0 sound effects.

- Project: Keyboard Soundpack #1 [Typing and Single Keystrokes]
- Author: unicaegames
- Source: https://opengameart.org/content/keyboard-soundpack-1-typing-and-single-keystrokes
- License: Creative Commons Zero 1.0 Universal (CC0 1.0)
- Derived files:
  - `res/raw/typing_click_1.ogg`
  - `res/raw/typing_click_2.ogg`
  - `res/raw/typing_click_3.ogg`
  - `res/raw/typing_click_4.ogg`

- Project: Typewriter sounds
- Author: Cassie-OrbitGames
- Source: https://opengameart.org/content/typewriter-sounds
- License: Creative Commons Zero 1.0 Universal (CC0 1.0)

- Project: Mechanical Sounds
- Author: BMacZero
- Source: https://opengameart.org/content/mechanical-sounds
- License: Creative Commons Zero 1.0 Universal (CC0 1.0)

Typing sound derivatives are included under `res/raw/typing_*.ogg`.

## Unicode CLDR Emoji Annotations

- Project: Unicode Common Locale Data Repository (CLDR)
- Source repository: https://github.com/unicode-org/cldr-json
- Source path used by generator: `cldr-json/cldr-annotations-full/annotations`
- License: Unicode License v3 (SPDX `Unicode-3.0`), copyright © 2015-2024 Unicode, Inc.; full copyright and permission notice in `assets/common/licenses/Unicode-3.0-CLDR.txt` (copy of `LICENSE` from cldr-json 49.0.0)

Plektra's local emoji search assets under `assets/common/emoji_search/*.tsv`
are generated from Unicode CLDR annotation data (CLDR 49.0.0) by `scripts/update_emoji_assets.py`.
The generated TSV files are filtered to the emoji set bundled with Plektra and normalized
for compact local lookup.

## Unicode Emoji and Unicode Character Database

- Project: Unicode Emoji 18.0 (`emoji-test.txt`) and Unicode Character Database 18.0 (`UnicodeData.txt`, `emoji-data.txt`)
- Source: https://www.unicode.org/Public/18.0.0/
- License: Unicode License v3 (SPDX `Unicode-3.0`), copyright © 1991-2026 Unicode, Inc.; full copyright and permission notice in `assets/common/licenses/Unicode-3.0.txt` (copy of https://www.unicode.org/license.txt)

The emoji categories under `assets/common/emoji/*.txt`, the symbol list `assets/common/symbols/symbols.tsv`
and the localized symbol names under `assets/common/symbol_search/*.tsv` (CLDR annotations) are generated
by `scripts/update_emoji_assets.py`.

## Noto Color Emoji

- Project: Noto Emoji, release `v2026-09-24-unicode18_0` (font version 2.057)
- Source: https://github.com/googlefonts/noto-emoji
- File: `assets/fonts/NotoColorEmoji-emojicompat.ttf` (unmodified)
- License: SIL Open Font License, Version 1.1 (`assets/common/licenses/OFL-1.1.txt`)

Plektra draws emoji in its own views with this font (offline, through AndroidX EmojiCompat).

## Flux Keyboard

- Project: Flux Keyboard 2.0.0
- Source: https://github.com/Flux-Sniffer-Mods/Flux-Keyboard
- License: GNU General Public License version 3

The kaomoji collection `assets/common/kaomoji/kaomoji.txt` (German search words added) and the
emoji/symbol/kaomoji pages, default skin tone and symbol pages are adapted from Flux Keyboard.

## Leipzig Corpora Collection / Wortschatz Leipzig

- Project: Leipzig Corpora Collection / Wortschatz Leipzig
- Project pages: https://corpora.uni-leipzig.de/ and https://wortschatz.uni-leipzig.de/
- Companion asset repository: https://github.com/pkb-rocks/plektra-dict
- License: Creative Commons attribution terms for the downloaded corpus/frequency-list data;
  the Leipzig frequency dictionary word lists are documented as CC-BY 3.0, while current
  downloadable corpus data may carry corpus-specific terms.

Plektra's bundled base dictionaries under `assets/common/dictionaries/*_base.json`
and the generated serialized dictionaries under `assets/common/dictionaries_serialized/*_base.dict`
are frequency-list derivatives built mainly from Leipzig Corpora Collection / Wortschatz Leipzig
word-frequency data, with project-maintained filtering, truncation, normalization, and additional
entries. The companion `plektra-dict` repository distributes larger downloadable `.dict` assets
and their manifests.

Provenance note: the maintained dictionary pipeline and current maintainer-provided sources point
mainly to Leipzig/Wortschatz frequency data. Some older bundled entries predate the current
documentation trail, so their exact upstream corpus IDs are not fully reconstructed here.

## eellak GSOC 2019 Greek Morphological Dictionary

- Project: GSOC 2019 - Development of a Greek open source Morphological dictionary and application of it to Greek spelling tools
- Source repository: https://github.com/eellak/gsoc2019-greek-morpho
- Source data used for `el_base.dict`: `data/spell_dict_with_freq.dic`
- License: GPLv3 for source code; CC BY-SA 3.0 for the produced morphological database

The downloadable Greek base dictionary distributed through the companion `plektra-dict`
repository is derived from the top frequency-ranked, letter-only entries in the eellak
Greek spelling dictionary with Plektra-specific filtering, truncation, and normalization.

## Plektra Base Neural Language Model (`R05a` DE+EN 27M INT8) & Tatoeba Corpus

- Model: Plektra Base Neural Language Model (`R05a_27M_stateless_int8.onnx` + `tokenizer.json`)
- Model license: GNU General Public License, Version 3 (`GPL-3.0-only`)
- Model SHA-256 (`R05a_27M_stateless_int8.onnx`): `fcf4aef74aa7618fc14c117397817c81fb98088700492b38247b9c04b0797c34`
- Tokenizer SHA-256 (`tokenizer.json`): `4c638b7d6e6b56d07d629112476e0920dd679a441c982827e23c3bb5b4efe4cf`
- Corresponding Source (training, filtering, tokenizer, ONNX export & quantization scripts): `tools/lm_training/`
- Upstream training corpus: **Tatoeba** (https://tatoeba.org/) — German and English sentences (`999,670` link-cleaned sentences)
- Upstream corpus license: Creative Commons Attribution 2.0 France (`CC BY 2.0 FR`), copyright Tatoeba contributors (https://tatoeba.org/en/terms_of_use)

The compact 26.75M-parameter Llama-style causal language model and 8k DE+EN byte-level BPE tokenizer are trained from scratch exclusively on Tatoeba German and English sentences (no third-party pretrained weights). Direct Nightly APKs may bundle the quantized INT8 model and tokenizer under `assets/models/plektra_lm/`, and the standalone model bundle is also published as a release artifact.

## ONNX Runtime

- Project: ONNX Runtime (`com.microsoft.onnxruntime:onnxruntime-android`)
- Source repository: https://github.com/microsoft/onnxruntime
- License: MIT License (copyright Microsoft Corporation)

Used for offline, on-device execution of the Plektra neural language model under the suggestion latency budget.
