# Plektra in the main F-Droid repository

Submit one file from [fdroiddata/metadata](../fdroiddata/metadata) per merge request to [fdroiddata](https://gitlab.com/fdroid/fdroiddata). The checked-in files document public source tags. They do not indicate that F-Droid has published an APK. Regenerate each file for the reviewed release before submission. A source tag alone does not establish that a GitHub release or a working APK exists.

## Switching installations

F-Droid signs each package with its own key. Android cannot install it over the same package signed by the upstream developer, or vice versa. Before switching, enable a second input method, export your settings and verify your backup. Removing the old installation deletes its local data. Install the new package, enable it in Android and import the backup. Stable and Nightly have distinct package IDs and can coexist. Stay on the same distribution and channel for in-place updates.

## Preparing a submission

Check [inclusion policy](https://f-droid.org/en/docs/Inclusion_Policy/), [build metadata](https://f-droid.org/en/docs/Build_Metadata_Reference/), [submission guide](https://f-droid.org/en/docs/Submitting_to_F-Droid_Quick_Start_Guide/) and the current [MR template](https://gitlab.com/fdroid/fdroiddata/-/blob/master/.gitlab/merge_request_templates/Default.md). Use a separate public, unprotected branch per package. Keep only the latest reviewed build in each new-app MR. Check existing requests in fdroiddata and RFP, attach screenshots and link public user evidence. Confirm upstream consent and follow the checklist in the template.

Use the reviewed **full commit SHA** as an independent input. These examples write into a fresh directory, never into the files used by the renderer. Set the two SHA variables and the exact Nightly tag from the release process. The Stable example targets 26.12 (26120000) and fails until its public tag matches.

```sh
set -eu
out=$(mktemp -d)
python3 scripts/fdroid-recipe.py stable v26.12 "$STABLE_SHA" > "$out/rocks.pkb.plektra.yml"
python3 scripts/fdroid-recipe.py nightly "$NIGHTLY_TAG" "$NIGHTLY_SHA" > "$out/rocks.pkb.plektra.nightly.yml"
python3 -B -m unittest scripts.tests.test_fdroid_recipe
```

For offline QA only, add `--candidate` with an existing local commit. Its output is marked and cannot prove that unpublished edits belong to that commit. Always regenerate without the flag after publication. Compare the resulting package, version and code with the release manifest or APK. Reject a moved tag or a reused version code. Stable monthly codes are YYMM0000. Review correction release codes separately before adding support for vYY.MM.N. Nightly uses the UTC Unix seconds and suffix from [nightly-version.sh](../scripts/nightly-version.sh) for `nightly/vYY.MM-nightly.DD.HHmmssZ`.

The app takes its release versions from Gradle properties. Reading defaults from the tagged Gradle file would give stale versions. F-Droid cannot derive the Nightly Unix time by extracting a numeric substring from the tag. Both recipes use manual updates. For each later release, verify the channel-specific public tag, append its build to the existing upstream history and update CurrentVersion and CurrentVersionCode. Do not copy a new-app file over upstream history.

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
