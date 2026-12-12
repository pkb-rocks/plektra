# Build and release scripts

Run scripts from the repository root.

## Custom dictionaries

[Build and import a Romanian dictionary](../docs/romanian-dictionary-import.md) with
`python3 convert_dictionaries.py INPUT OUTPUT --scale-frequencies` and
`python3 scripts/preprocess_dictionaries.py INPUT --output-dir DIRECTORY`.
Both tools retain their existing batch behavior when run without arguments.

## Stable and Nightly releases

Use [local release preparation](../docs/release-preparation.md) for a matched
Stable and Nightly pair, interactive PIV signing and verified GitHub drafts.
This also prepares Full Play AABs and unsigned F-Droid comparison APKs.
Publication and Play distribution remain maintainer actions.

```sh
version=$(date -u +%y.%m)
stamp=$(date -u +%Y%m%d.%H%M%S)
python3 scripts/release.py check "$version" --timestamp "$stamp"
```

Keep these values for `prepare`, `sign` and `drafts`. For example, Stable
26.12 uses code 26120000. The Nightly code comes from `nightly-version.sh`.
Use the same timestamp after an interruption. Only matching verified jobs
are reused.

## Individual unsigned builds

```sh
scripts/build-nightly-release-unsigned.sh "$version" release/nightly-full.apk --timestamp "$stamp"
scripts/build-nightly-release-unsigned.sh "$version" release/nightly-fdroid.apk --timestamp "$stamp" --fdroid
scripts/build-stable-release-unsigned.sh 26.12 26120000 --output-apk release/stable-full.apk
scripts/build-fdroid.sh 26.12 26120000
```

Use `--variant no-accessibility` for a reduced GitHub APK. The F-Droid
wrapper uses the Stable unsigned helper and its portable SHA-256 calculation.
Individual builds require a clean checkout with no ignored inputs under
`app/src`, `app/libs` or `gradle`. The matched release plan builds in a temporary
tree extracted from the pinned commit.

## Historical paths

`build-nightly.sh` and `build-release.sh` retain local keystore builds.
Their old `--publish` flag now fails before building. Use the reviewed
`release.py drafts` flow instead. The manual Android workflows in
`debug.yml` and `release.yml` only upload unsigned Actions artifacts.
Neither workflow signs, creates tags or publishes a release.

## Nightly debug builds

```sh
scripts/build-nightly-debug.sh "$version"
scripts/build-nightly-debug.sh "$version" --install --device "$serial"
```
