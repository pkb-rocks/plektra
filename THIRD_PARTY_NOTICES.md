# Third-party Notices

Pastiera is licensed under the GNU General Public License version 3. Some components are derived from third-party open source projects and retain their original attribution requirements.

## Android Open Source Project LatinIME

- Project: Android Open Source Project, LatinIME (`platform/packages/inputmethods/LatinIME`)
- Source repository: https://android.googlesource.com/platform/packages/inputmethods/LatinIME
- Pinned source revision used as reference: `127336e9f29d69607eab55982324b210279ae8c5`
- License: Apache License, Version 2.0
- License text: `third_party/licenses/Apache-2.0.txt`

### Derived scope

Pastiera's full virtual keyboard mode uses AOSP LatinIME as a reference for keyboard geometry and visual assets:

- `app/src/main/java/rocks/pkb/plektra/inputmethod/aospkeyboard/AospKeyboardView.kt`
- AOSP-derived keyboard background, key, spacebar, preview, popup and selected-popup `.9.png` resources under:
  - `app/src/main/res/drawable-mdpi/`
  - `app/src/main/res/drawable-hdpi/`
  - `app/src/main/res/drawable-xhdpi/`
  - `app/src/main/res/drawable-xxhdpi/`
  - `app/src/main/res/drawable-xxxhdpi/`

## OpenGameArt Typing Sounds

Pastiera includes short typing sound samples derived from CC0 sound effects.

### Keyboard Soundpack #1 [Typing and Single Keystrokes]

- Author: unicaegames
- Source: https://opengameart.org/content/keyboard-soundpack-1-typing-and-single-keystrokes
- License: Creative Commons Zero 1.0 Universal (CC0 1.0)
- Derived files:
  - `app/src/main/res/raw/typing_click_1.ogg`
  - `app/src/main/res/raw/typing_click_2.ogg`
  - `app/src/main/res/raw/typing_click_3.ogg`
  - `app/src/main/res/raw/typing_click_4.ogg`

### Typewriter sounds

- Author: Cassie-OrbitGames
- Source: https://opengameart.org/content/typewriter-sounds
- License: Creative Commons Zero 1.0 Universal (CC0 1.0)

### Mechanical Sounds

- Author: BMacZero
- Source: https://opengameart.org/content/mechanical-sounds
- License: Creative Commons Zero 1.0 Universal (CC0 1.0)

Typing sound derivatives are included under `app/src/main/res/raw/typing_*.ogg`.

## Unicode CLDR Emoji Annotations

- Project: Unicode Common Locale Data Repository (CLDR)
- Source repository: https://github.com/unicode-org/cldr-json
- Source path used by generator: `cldr-json/cldr-annotations-full/annotations`
- License: Unicode License v3 (SPDX `Unicode-3.0`), copyright © 2015-2024 Unicode, Inc.; full copyright and permission notice in `third_party/licenses/Unicode-3.0-CLDR.txt` (copy of `LICENSE` from cldr-json 49.0.0)

Pastiera's local emoji search assets under `app/src/main/assets/common/emoji_search/*.tsv`
are generated from Unicode CLDR annotation data (CLDR 49.0.0) by `scripts/update_emoji_assets.py`.
The generated TSV files are filtered to the emoji set bundled with Pastiera and normalized
for compact local lookup.

## Unicode Emoji and Unicode Character Database

- Project: Unicode Emoji 18.0 (`emoji-test.txt`) and Unicode Character Database 18.0 (`UnicodeData.txt`, `emoji-data.txt`)
- Source: https://www.unicode.org/Public/18.0.0/
- License: Unicode License v3 (SPDX `Unicode-3.0`), copyright © 1991-2026 Unicode, Inc.; full copyright and permission notice in `third_party/licenses/Unicode-3.0.txt` (copy of https://www.unicode.org/license.txt)

The emoji categories under `app/src/main/assets/common/emoji/*.txt`, the symbol list `app/src/main/assets/common/symbols/symbols.tsv`
and the localized symbol names under `app/src/main/assets/common/symbol_search/*.tsv` (CLDR annotations) are generated
by `scripts/update_emoji_assets.py`.

## Noto Color Emoji

- Project: Noto Emoji, release `v2026-09-24-unicode18_0` (font version 2.057)
- Source: https://github.com/googlefonts/noto-emoji
- File: `app/src/main/assets/fonts/NotoColorEmoji-emojicompat.ttf` (unmodified)
- License: SIL Open Font License, Version 1.1 (`third_party/licenses/OFL-1.1.txt`)

Pastiera draws emoji in its own views with this font (offline, through AndroidX EmojiCompat).

## Urbanist

- Project: Urbanist, release `1.330` (tag commit `cdcd01ab1efda2cdc7ae5453209de0f06ab1a7b4`)
- Source: https://github.com/coreyhu/Urbanist (`fonts/ttf/`)
- Copyright 2024 The Urbanist Project Authors
- Files (unmodified static instances):
  - `app/src/main/res/font/urbanist_regular.ttf` (`Urbanist-Regular.ttf`, SHA-256 `5087876c5fc6ab724a6581fb1fac979299e614669d325bbc6ccd7a34427ee4f6`)
  - `app/src/main/res/font/urbanist_medium.ttf` (`Urbanist-Medium.ttf`, SHA-256 `822aac8639a7a237069740fb4f0c54b33646c4697603ebbcdeb4393a0bd33a8a`)
  - `app/src/main/res/font/urbanist_semibold.ttf` (`Urbanist-SemiBold.ttf`, SHA-256 `81b9e2de8b20847e4e4a446013f5f927dfb977815cc678208e40301b1169b372`)
  - `app/src/main/res/font/urbanist_bold.ttf` (`Urbanist-Bold.ttf`, SHA-256 `705e54e1ed043bda946e0e44c697c15d1745139d7aa85e8b1d5a1fc31e863cfb`)
- License: SIL Open Font License, Version 1.1; upstream `OFL.txt` with copyright notice in
  `third_party/licenses/Urbanist-OFL.txt`, shipped in the app as `assets/common/licenses/Urbanist-OFL.txt`

Plektra renders the app and keyboard text with Urbanist when the font setting is on, drawn 3 % wider
(horizontal text scale 1.03, applied at layout and measurement time). The font files themselves are unchanged.

## Flux Keyboard

- Project: Flux Keyboard 2.0.0
- Source: https://github.com/Flux-Sniffer-Mods/Flux-Keyboard
- License: GNU General Public License version 3

The kaomoji collection `app/src/main/assets/common/kaomoji/kaomoji.txt` (German search words added) and the
emoji/symbol/kaomoji pages, default skin tone and symbol pages are adapted from Flux Keyboard.

## Dictionaries

### English, German and Italian base dictionaries

Plektra derives its three bundled dictionaries from the [Android Open Source Project LatinIME v54 word lists](https://android.googlesource.com/platform/packages/inputmethods/LatinIME/+/127336e9f29d69607eab55982324b210279ae8c5/dictionaries/).
For each of `de`, `en` and `it`, the first 50,000 entries after a stable sort by descending
frequency in `<language>_wordlist.combined.gz` match the original Plektra lists.
Plektra normalizes words, indexes prefixes and serializes the data as CBOR.
The English primary index excludes five archaic forms. The German dictionary includes
the separately credited supplement below.

The [upstream package](https://android.googlesource.com/platform/packages/inputmethods/LatinIME/+/127336e9f29d69607eab55982324b210279ae8c5/Android.bp)
declares Apache-2.0. Its complete notice, including the attribution to Lexiteria LLC,
is reproduced in `third_party/licenses/LatinIME-NOTICE.txt`. The upstream notice does not specify which languages
the additional attribution covers.

### German everyday words

The German supplement uses 265 ranks from [Hermit Dave’s FrequencyWords, German 2018](https://github.com/hermitdave/FrequencyWords/blob/525f9b560de45753a5ea01069454e72e9aa541c6/content/2018/de/de_50k.txt).
The source data and adapted rank data are licensed under [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/).
Plektra selected words, adjusted capitalization and mapped ranks to capped frequency bands.
Eight additional entries have editorial frequencies. The ranking is based on
[OPUS OpenSubtitles](https://opus.nlpl.eu/OpenSubtitles/), with data from [OpenSubtitles](https://www.opensubtitles.org/).
See P. Lison and J. Tiedemann, *OpenSubtitles2016*, LREC 2016.

### Optional dictionaries

The [companion repository](https://github.com/pkb-rocks/plektra-dict#corpus-sources-and-credits)
documents the [Leipzig Corpora Collection](https://corpora.uni-leipzig.de/) frequency lists
used for the Czech, Hungarian, Swedish and Turkish downloads, including corpus identifiers
and archive checksums.

## Optional on-device language models

Plektra downloads language models separately on request. The model weights and tokenizers
are trained from scratch on sentences contributed to [Tatoeba](https://tatoeba.org/en/terms_of_use)
under [CC BY 2.0 France](https://creativecommons.org/licenses/by/2.0/fr/).
Each archive contains the license, a model card and the training source reference.
See [Plektra language packs](https://github.com/pkb-rocks/plektra-dict) for the corresponding sources.

## ONNX Runtime

- Artifact: `com.microsoft.onnxruntime:onnxruntime-android:1.23.0`
- Source: [Microsoft ONNX Runtime v1.23.0](https://github.com/microsoft/onnxruntime/tree/be835efc56aca19b8e810538ec93c8e150e0fc61)
- [MIT License](https://github.com/microsoft/onnxruntime/blob/be835efc56aca19b8e810538ec93c8e150e0fc61/LICENSE), copyright Microsoft Corporation, included verbatim in `third_party/licenses/ONNXRuntime-MIT.txt`
- [Upstream third-party notices](https://github.com/microsoft/onnxruntime/blob/be835efc56aca19b8e810538ec93c8e150e0fc61/ThirdPartyNotices.txt), included verbatim in `third_party/licenses/ONNXRuntime-ThirdPartyNotices.txt`

Used for offline, on-device execution of the Plektra neural language model under the suggestion latency budget.


<!-- vendored wireless-ADB -->
## Shizuku wireless-ADB implementation (vendored)

- Project: Shizuku, by RikkaApps
- Source repository: https://github.com/RikkaApps/Shizuku
- License: Apache License, Version 2.0
- License text: `third_party/licenses/Apache-2.0.txt`
- Vendored source: `app/src/main/java/moe/shizuku/manager/adb/` (AdbClient, AdbKey, AdbMdns, AdbMessage, AdbPairingClient, AdbPairingService, AdbProtocol, AdbException; see the NOTICE file there)

Plektra's embedded broker pairs with the device's own Wireless debugging using Shizuku's ADB pairing and connection classes, vendored with the original `moe.shizuku.manager.adb` package name. This is separate from the optional Shizuku integration.

The bundled prebuilt native library `libadb.so` (`app/src/main/jniLibs/arm64-v8a/libadb.so`, arm64-v8a only) is built from the Shizuku project's native `adb` module, which incorporates BoringSSL for the SPAKE2 pairing handshake and TLS. BoringSSL is distributed under the OpenSSL License / ISC-style terms documented in its source (https://boringssl.googlesource.com/boringssl). The JNI entry class name `moe/shizuku/manager/adb/PairingContext` is hardcoded in the binary and is therefore preserved in the vendored Kotlin sources.

Provenance (verified 2026-10-06): `libadb.so` is byte-identical to `lib/arm64-v8a/libadb.so` in the official Shizuku v13.6.0 release APK (https://github.com/RikkaApps/Shizuku/releases/tag/v13.6.0, `shizuku-v13.6.0.r1086.2650830c-release.apk`, signed CN=Rikka), unmodified: sha256 `a4257bc05ace812afa60a81e656724a07691edd08868dc90caab3bc6d0a49207`, BuildID `dfca36a85f1a4828b17a181e6ad4235dff758df2`.
