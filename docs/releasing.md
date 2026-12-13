# Releasing

Use [local release preparation](release-preparation.md) for a matched pair and [F-Droid verification](fdroid.md) for automatic updates. Plektra uses calendar versions.

- Stable: `YY.MM`, for example `26.10`
- Stable tag: `vYY.MM`, for example `v26.10`
- Nightly: `YY.MM-nightly.DD.HHmmssZ`
- Nightly tag: `nightly/vYY.MM-nightly.DD.HHmmssZ`

Canonical Stable and Nightly APKs are signed with separate hardware-backed PIV keys. Play builds use separate app IDs and separate hardware-backed upload keys; Google Play applies its own app-signing key to delivered packages.

Release work must verify the package name, version, channel icon, update source, signature, SBOM, source archive, checksums, and release notes before publication. Signing and publication remain explicit maintainer actions.

## Local Google Play API access

The local Play helper uses the `Plektra Play` Cloud project (`pkb-rocks-plektra-play`).
Each channel has its own service account and access to its own app:

| Channel | Play package | Service account |
| --- | --- | --- |
| Nightly | `rocks.pkb.plektra.unsovereign.nightly` | `plektra-nightly-release` |
| Stable | `rocks.pkb.plektra.unsovereign` | `plektra-stable-release` |

Configure both accounts with app-level permissions to read app and quality information,
manage drafts, release to test and production tracks, manage testers, edit store
listings, manage policy declarations, and manage deep links. Google's production
permission also includes device exclusions and Play App Signing. Store-listing
permission also includes pricing and in-app product configuration.
Do not grant account-wide permissions, administrator access, financial-data
access, order management, or review-response permissions.

Store the JSON keys outside the checkout at:

```text
~/.config/pkb-rocks/google-play/plektra-nightly-service-account.json
~/.config/pkb-rocks/google-play/plektra-stable-service-account.json
```

The containing directory must have mode `0700`, and the key file must have mode
`0600`. The helper checks the account identity and these permissions before
authentication. The API credential is separate from the AAB upload signing key.

### Hardware-backed upload keys

Both RSA4096 upload keys were generated on the maintainer's YK1 token:

| Channel | PIV slot | PIN policy | Touch policy |
| --- | --- | --- | --- |
| Stable | `83` | Once per session | Every signature |
| Nightly | `84` | Never | Never |

The Nightly upload key can sign unattended while the token is connected.
Stable requires the maintainer's PIN and physical touch. The private keys remain
on the token. Existing APK signing keys retain their original policies.

Public certificates and the signing manifest are stored at
`~/.config/pkb-rocks/google-play/upload-signing/`. The manifest records the token
serial, certificate fingerprints, policies and PKCS#11 aliases. Verify the
expected token and certificate when configuring bundle signing; do not rely on
a fixed PKCS#11 slot index. The bundle-signing helper uses these identities; each channel is registered in
Play by its first signed bundle upload.

### Preparing drafts for the two test tracks

Use the [paired release workflow](release-preparation.md) to prepare and sign both channels
with a shared UTC build timestamp. Use that same timestamp below. Stable and Nightly have
separate service accounts, upload keys and Play packages. The manual GitHub workflow
builds unsigned verification artifacts only.

Read tracks and bundles with `uv run --script scripts/play-release.py --channel stable status`
or the same command with `--channel nightly`. The helper reuses a tracked edit if available.
Otherwise it creates and discards a temporary read edit. Use one release workstation at a time.
Opening a new edit with the same account on a different machine can invalidate an existing edit.

Preview both closed-test drafts together. The script verifies both signed bundles against
the clean checkout, build plan, packages, version codes, upload certificates and digests.
Each notes file in `.github/release-templates/play-{stable,nightly}.json` maps language
codes to text of at most 500 characters.

```sh
uv run --script scripts/play-release.py pair 26.12 --timestamp "$stamp" --track alpha
```

By default both packages use the same test track. To keep Nightly on the
internal track while Stable uses closed testing, add `--nightly-track internal`
to both preview and execution. Inspect existing drafts for each package first.
The helper preserves a populated draft belonging to another release.

Check both plans. To prepare both **uncommitted** edits, repeat the command with
`--execute APPROVAL`, using the printed approval hash. Changes to either plan invalidate
the approval. Both account configurations and any pending edits are checked first.
A failure stops the sequence and the output shows each channel's progress.
The helper validates the test draft,
checks the full returned track against the previous releases and the new draft, and refuses
to replace an unrelated draft. An unexpected extra or missing release stops validation.
It records progress
under `~/.local/state/pkb-rocks/google-play/`. Repeating the exact command reconciles the
remote bundle and draft before retrying an interrupted operation. The returned bundle
digest and version code must match the signed file. An expired or invalidated edit
remains in the local history. To explicitly discard a live edit, select the channel
and run `discard --id EDIT_ID --execute` using the ID from its record.

Google returns an expiry time. This is a temporary [API edit](https://developers.google.com/android-publisher/edits).
It becomes a saved Console change only after a separate commit. Changes in Play Console
can discard it. The helper never commits the edit, submits the app for review or distributes it.
The `play-nightly.py` symlink selects Nightly by default.

## Preparing an unsigned Nightly

Build the canonical release APK locally with a single UTC timestamp:

```sh
timestamp=$(date -u +'%Y%m%d.%H%M%S')
scripts/build-nightly-release-unsigned.sh 26.10 \
  ".local-work/releases/26.10/plektra-nightly-unsigned.apk" \
  --timestamp "$timestamp"
```

The script checks the application ID, CalVer version, version code, non-debuggable build and absence of an APK signature. Release APKs include a CycloneDX SBOM generated from that variant's runtime dependencies.

When the relevant unit checks have already passed, `--skip-unit-tests` builds without repeating the complete release unit suite. Device acceptance remains a separate check.

The next Nightly's user-facing notes are in [next-nightly.md](../.github/release-templates/next-nightly.md). Keep [nightly-highlights.md](../.github/release-templates/nightly-highlights.md) within F-Droid's 500-character limit. The first release's notes remain in [first-nightly.md](../.github/release-templates/first-nightly.md). Prepare a source archive from the exact release commit, extract the embedded SBOM and record SHA-256 checksums alongside the unsigned APK.

Sign the reviewed APK with `scripts/sign-plektra-nightly-apk-piv.sh` in the maintainer's interactive terminal. Final verification and publication use the signed APK and its checksum. Record its exact source commit and CalVer tag in the release metadata.

For a prepared two-APK Nightly directory containing `release-metadata.json` and
`SHA256SUMS.unsigned.txt`, sign both variants in one interactive run:

```sh
python3 scripts/sign-nightly-release.py .local-work/releases/VERSION
```

The batch signer checks the prepared inputs, asks for the PIV PIN once and signs
both APKs without additional Yes prompts. The PIN travels through memory pipes
and is not placed in arguments, environment variables, files or logs. Touch the
YubiKey when it requests a touch. A failed operation stops the run without an
automatic PIN retry. Running the command again verifies and skips completed APKs.
After both signatures pass verification, it creates `SHA256SUMS.txt`.

Unsigned build helpers also check the ELF LOAD segments and ZIP alignment of all
packaged 64-bit native libraries. The same check runs on the representative
release APK in CI. A failing native alignment check blocks delivery.

Both Nightly variants and the representative CI release also check that the
minified APK retains ONNX Runtime's JNI constructors. During device acceptance,
install a catalog pack and enable suggestions in the active bar profile. Record
`adb shell dumpsys activity service <IME-component> plektra-lm` before and after a word
and a space. Verify that the expected model is loaded and its `neuralCompletedCount`
increases without restarting the IME. Visible suggestions alone also occur with the
offline dictionary. Repeat without a model to verify offline typing.

## Building and signing Play bundles

Install Google's `bundletool.jar` at
`~/.local/share/agent-tools/android/bundletool.jar`. Use JDK 21 and the installed
YubiKey Manager Python runtime, which provides the official Yubico SDK.

```sh
scripts/build-play-bundle-unsigned.sh nightly 26.10 /path/to/nightly-unsigned.aab 20261007.214711
/opt/homebrew/opt/ykman/libexec/bin/python scripts/sign-play-bundle-piv.py \
  --channel nightly /path/to/nightly-unsigned.aab /path/to/nightly.aab

scripts/build-play-bundle-unsigned.sh stable 26.10 /path/to/stable-unsigned.aab
/opt/homebrew/opt/ykman/libexec/bin/python scripts/sign-play-bundle-piv.py \
  --channel stable /path/to/stable-unsigned.aab /path/to/stable.aab
```

Stable signing runs in the maintainer's Terminal for the PIN and touch. Nightly
signing requires neither. No PIN is stored or passed in command arguments.
The JDK `JarSigner` builds the JAR signature; the official Yubico SDK performs
the RSA operation on the token. This avoids the login requested by Java's
PKCS#11 keystore even for a PIN Never key.

The build checks the package, version, non-debuggable manifest and matching
embedded SBOM. Signing checks the channel, token, certificate and hardware
policies. Every bundle entry is verified against the expected upload certificate
before the signed output is saved. Existing output files are not overwritten.

A first bundle upload registers its signing certificate as the app's upload
certificate. Check its SHA-256 in Play Console's App signing page against the
local manifest. Google's app-signing certificates are separate.

A new API edit created by the same account invalidates its previous edit. The
status helper therefore refuses to create another edit while an upload is
pending locally. Save or explicitly discard that upload before running status.
For initial draft apps, Google may reject `changesNotSentForReview=true`; use
Play Console's **Save as draft** to retain the draft without submitting it for
review. Keep the upload certificate and saved draft status as verification
records before proceeding with publication.

## Stable APK variants

The `stable` and `stableNoAccessibility` flavors share the canonical Stable
package ID, version and PIV signing configuration. They replace each other while
preserving app data. The reduced variant omits the Clicks launcher-button
accessibility service; normal keyboard features and TalkBack remain available.

Build both variants with the same version and version code:

```sh
scripts/build-stable-release-unsigned.sh 26.10 26100000 --variant full --output-apk /path/to/Plektra-26.10-full-unsigned.apk
scripts/build-stable-release-unsigned.sh 26.10 26100000 --variant no-accessibility --output-apk /path/to/Plektra-26.10-no-accessibility-unsigned.apk
```

The helper runs each variant's Debug unit tests and verifies the unsigned Release
APK's identity, version and service presence. Use `--skip-unit-tests` only after
the corresponding suite has passed for the same source and version parameters.
Both APKs contain a variant-specific runtime SBOM. Sign both with
`scripts/sign-plektra-stable-apk-piv.sh`; final asset names are
`Plektra-VERSION-full.apk` and `Plektra-VERSION-no-accessibility.apk`.

## Nightly APK variants

The `nightly` and `nightlyNoAccessibility` flavors share the canonical Nightly
package ID, version and PIV signing configuration. They replace each other when
installed; they do not create separate apps. Build both with the same timestamp:

```sh
scripts/build-nightly-release-unsigned.sh 26.10 /path/to/Plektra-VERSION-full.apk --timestamp 20261008.100000
scripts/build-nightly-release-unsigned.sh 26.10 /path/to/Plektra-VERSION-no-accessibility.apk --variant no-accessibility --timestamp 20261008.100000
```

Replace `VERSION` with the generated `full_version`. The release assets must be
named exactly `Plektra-VERSION-full.apk` and
`Plektra-VERSION-no-accessibility.apk`. Both use
`scripts/sign-plektra-nightly-apk-piv.sh` and the same public signing lineage.
The build helper verifies the unsigned APK's package, version and service
presence before copying it to the requested output.

The reduced APK omits the Clicks accessibility service from its merged manifest
and hides its setup and launcher-button remapping controls. Normal keyboard
features and TalkBack support remain available. Clicks launcher-button
interception requires the full APK.

The installed build selects its own variant during GitHub update checks. Missing,
ambiguous or insecure matching assets leave the release-page link available
without a direct APK download. The full build also accepts the previous exact
`Plektra-VERSION-github.apk` filename; the reduced build never accepts that file.

For the transition, first publish a full-only Nightly containing the new selector,
then offer both variants. Older installed builds choose the first APK in GitHub's
asset list: keep the full APK first in every two-APK release and verify the asset
order returned by the GitHub API before publication. Never publish both the
legacy and the new full filename together; that is an ambiguous full download.
