# Plektra in the main F-Droid repository

## Automatic updates and reproducible builds

Once per channel, submit a recipe for a public tag that contains [gradle/release.properties](../gradle/release.properties) and has a public signed `Plektra-<version>-fdroid.apk` release asset. Use the same hardware-backed signing certificate as the direct channel. The YubiKey stays with the maintainer. F-Droid builds the tagged source independently, checks the signed reference against its build and pins the authorized certificates via `AllowedAPKSigningKeys`. See [F-Droid reproducible builds](https://f-droid.org/en/docs/Reproducible_Builds/).

For regular updates, [release.py](../scripts/release.py) records both version codes in the upstream release commit. The tag supplies the version name. Gradle reads the stamped values when building with the F-Droid flag. The bot uses `UpdateCheckMode: Tags` and `UpdateCheckData` to read the matching code. With `AutoUpdateMode: Version`, it copies the last build recipe and updates the version, code and revision. The recipe contains no version-specific Gradle overrides. Changes to build instructions, signing keys or asset names still require metadata review.

| Channel | Matching tag | Code | Package |
| --- | --- | --- | --- |
| Stable | `vYY.MM` | `YYMM0000` | `rocks.pkb.plektra` |
| Nightly | `nightly/vYY.MM-nightly.DD.HHmmssZ` | UTC Unix seconds | `rocks.pkb.plektra.nightly` |

The [reference builds](../fdroiddata/metadata) use the last published Stable release (26.10) and the original timestamped December Nightly source. The earlier 26.12 Stable candidate never shipped. Both references predate the machine-readable version file and need explicit version properties. The generator verifies the stamped file for newer releases and enables automatic updates. Keep existing downstream build history when migrating a listing.

## Switching installations

Stable and Nightly can coexist. For an in-place update, Android requires compatible signing identities and a suitable version code. Check the installed certificate before switching distributions. If a reinstall is necessary, enable a second input method first, export your settings and verify the backup. Uninstalling deletes local data.

## Preparing a submission

Check [inclusion policy](https://f-droid.org/en/docs/Inclusion_Policy/), [build metadata](https://f-droid.org/en/docs/Build_Metadata_Reference/), [submission guide](https://f-droid.org/en/docs/Submitting_to_F-Droid_Quick_Start_Guide/) and the current [MR template](https://gitlab.com/fdroid/fdroiddata/-/blob/master/.gitlab/merge_request_templates/Default.md). Use a separate public, unprotected branch per package. Keep only the latest reviewed build in each new-app MR. Check existing requests in fdroiddata and RFP, attach screenshots and link public user evidence. Confirm upstream consent and follow the checklist in the template.

The [local release command](release-preparation.md) produces a candidate YAML per channel under `release/<nightly-version>/<channel>/fdroid/`. After publication, regenerate the first submission with verified public tags and the reviewed full commit SHA. Use a separate merge request in [fdroiddata](https://gitlab.com/fdroid/fdroiddata) for each package.

```sh
set -eu
out=$(mktemp -d)
python3 scripts/fdroid-recipe.py stable "$STABLE_TAG" "$STABLE_SHA" > "$out/rocks.pkb.plektra.yml"
python3 scripts/fdroid-recipe.py nightly "$NIGHTLY_TAG" "$NIGHTLY_SHA" > "$out/rocks.pkb.plektra.nightly.yml"
python3 -B -m unittest scripts.tests.test_fdroid_recipe
```

Check all three SHA-256 certificate fingerprints in A, B, C order against the public signing lineage for that package. Stable and Nightly have disjoint lists. A remains the only active signer accepted by the local release verifier. Listing B and C prepares F-Droid for future rotation. The historical recipes without `Binaries` stay unchanged. Check the active certificate and the exact binary URL after substituting `%v`. Confirm that the download works anonymously. The bot needs a durable public release asset. A private draft or temporary Actions artifact cannot serve that purpose. Run `rewritemeta` in the target checkout to apply its YAML formatting.

## Build and verification

Run the following inside a disposable fdroiddata checkout **for one app at a time** after copying the generated YAML into metadata. Use the other app ID for Nightly. Inspect any rewrite and every CI report.

```sh
id=rocks.pkb.plektra
fdroid readmeta
fdroid rewritemeta "$id"
fdroid lint "$id"
fdroid checkupdates --auto --allow-dirty "$id"
fdroid scanner --refresh --exit-code "$id"
fdroid build --verbose --test --latest "$id"
python3 tools/check-fastlane.py "$id"
```

Run `fdroid scanner --exit-code path/to/unsigned.apk` on the actual resulting APK. Verify the manifest, signature absence, SBOM, native alignment, ONNX JNI linkage, disabled GitHub updater and absence of bundled ONNX models. For local app builds with the same properties use [build-fdroid.sh](../scripts/build-fdroid.sh) for Stable or [build-nightly-release-unsigned.sh](../scripts/build-nightly-release-unsigned.sh) with `--fdroid --timestamp YYYYMMDD.HHMMSS` for Nightly. Check that the Nightly endpoint matches the recipe. A local app build does not exercise F-Droid's source preparation.

The 26.12 build uses Gradle 8.13, AGP 8.11.0, Kotlin 2.0.21, JDK 17, compile/target SDK 36, minimum SDK 29 and arm64-v8a by default. From `app/`, Gradle builds `assembleStableRelease` or `assembleNightlyRelease`. Expect `app/build/outputs/apk/<flavor>/release/app-<flavor>-release-unsigned.apk`. Both recipes select the full flavor, including the optional accessibility service. Direct downloads use different updater settings and may bundle model files. They cannot serve as verification binaries for these F-Droid builds.

## Source and service review

- Review the [third-party notices](../THIRD_PARTY_NOTICES.md) and release SBOM. Resolve any missing source, redistribution permissions or attribution for bundled dictionaries and derived practice lists. A clean scanner result does not verify asset licenses.
- The F-Droid flag disables the GitHub updater and bundled model assets. The ONNX runtime comes from Maven Central. For optional model downloads, check the live and bundled catalogs, public URLs, SHA-256, license and corresponding training/export source for every model. Verify explicit user choice, archive contents and offline typing without downloads. Distinguish catalog refreshes from model downloads. Disclose the external data path in the MR.
- Declare optional cloud dictation and the links to FUTO Voice Input and Clicks Keyboard under [Anti-Features](https://f-droid.org/en/docs/Anti-Features/). Review [Nightly training](typing-training.md) consent and encrypted sharing. Stable omits the endpoint.
- Verify that upstream Fastlane en-US descriptions and screenshots identify the intended channel. The [Name field](https://f-droid.org/en/docs/Build_Metadata_Reference/#Name) overrides the shared Fastlane title in the F-Droid index. Check that the two listings use “Plektra” and “Plektra Nightly”.
