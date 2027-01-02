# Local Stable and Nightly preparation

Prepare the monthly Stable and a timestamped Nightly together on Linux. Signing stays on the local YubiKey. Only the explicitly approved GitHub draft stage uploads files.

## Set the versions once

Run this in the upstream checkout while preparing the normal release commit.

```sh
python3 scripts/release.py stamp
```

This takes one UTC reading and writes [gradle/release.properties](../gradle/release.properties). Review and include that file in the release commit. The remaining commands read the same values. For a scheduled release, pass both the month and UTC timestamp, for example `stamp 27.01 --timestamp 20270101.000000`. That example yields `v27.01` (27010000) and `nightly/v27.01-nightly.01.000000Z` (1798761600). For a separate Nightly within an already tagged month use `stamp --nightly-only` and the [individual Nightly build](releasing.md#preparing-an-unsigned-nightly). Never reuse a published version code for a different commit.

Use a clean checkout of the reviewed commit. The reference environment is Linux, Temurin 17, Android SDK 36, Build Tools 36.0.0, command-line tools and bundletool 1.18.3 at `~/.local/share/agent-tools/android/bundletool.jar`. Use Python 3.11.4+ with tar extraction filters, Bash, Git, age and age-keygen. Set JAVA_HOME and PATH consistently. Keep the same JDK distribution and build for both passes. JVM compression libraries can produce different ZIP bytes for identical uncompressed entries. The release asset cache records the Java vendor and runtime version.

## Prepare and review

```sh
python3 scripts/release.py prepare
python3 scripts/release.py check
```

Start `prepare` once. It builds the eight unsigned packages first on the packaging lane. As soon as it prints `Signing ready`, compare the displayed digest of `SHA256SUMS.unsigned.txt` and start `sign` in another terminal. Keep `prepare` running. It reports elapsed time to signing readiness and to completion of all checks for this invocation. Resuming measures only the remaining work.

The packaging and QA lanes use separate archives of the same commit. With the local `android-gradle` coordinator installed at `~/gits/GitHub/agent-config/tools/android-gradle` or specified by absolute path in `PLEKTRA_GRADLE_COORDINATOR`, they use slots 1 and 2. Reserve both slots for the pair. R8 uses a 6 GiB heap, QA uses 4 GiB, and both compile Kotlin in process. Before each Gradle invocation a shared lock allows overlap only with sufficient Linux memory and cgroup headroom, low memory pressure and quiet swap. Use `prepare --serial` to sequence the lanes explicitly. Without the coordinator, preparation runs sequentially with the project wrapper.

Before preparation, `check` prints the plan without building. Afterwards it validates the commit, build commands, unsigned checksums, QA and rebuild receipts. During QA it can report matching signing inputs and still exit nonzero because delivery is blocked. The release tools reject the withdrawn Nightly, downgrades against the reference recipes and reused codes on a different commit.

The new directory `release/<nightly-version>/` contains the commit and
versions, unsigned checksums and two channel directories, each with

- `github/` for Full and NoAccessibility APKs, extracted SBOMs and source archive
- `play/` for the Full AAB
- `fdroid/` for the unsigned F-Droid build and a local candidate recipe

Preparation extracts the pinned commit with `git archive` into a temporary
directory for the build. Ignored assets, generated outputs and local SDK
properties stay in the original checkout. Set ANDROID_HOME or ANDROID_SDK_ROOT
if the SDK is outside the standard location. Each build explicitly sets and
checks the commit and clean state in generated BuildConfig.

The pair runs one full StableDebug suite with the [nine public model tests](../ci/README.md#public-lm-bundles-and-mandatory-model-tests) and age interoperability. The first run downloads and verifies the eight model bundles unless PLEKTRA_LM_BUNDLES_DIR points at an existing local collection. Both direct and F-Droid variant checks cover all generated manifests and build flags. StableDebug lint must pass the reviewed error baseline. NightlyRelease and both Play releases also exercise their channel-specific code.
The helpers check package, version, debuggability, accessibility service,
signature absence and embedded SBOM. APK checks include native alignment
and ONNX JNI constructors. Play uses bundletool validation. Builds pin
`arm64-v8a` and disable bundled language models. The archive checks enforce
both constraints. Generated BuildConfig checks require an empty training URL
except for direct Nightly and Nightly F-Droid, where voluntary sharing uses
`https://plektra.pkb.rocks`. Compare F-Droid inputs with the channel recipe.
Review the source, checksums, notes, channel icons, update behavior and device
acceptance described in [Releasing](releasing.md). Keep a trusted copy of the
unsigned checksum list. A local list alone cannot authenticate its own origin.

If a build fails, correct the cause and repeat `prepare` with the same
timestamp in the same checkout. The command records the commit, versions and
build commands in `release.json` before starting. Each successful job stores
a SHA-256 receipt and its output together under `.verified/`. The visible
file is a hard link to that output. Keep the directory on a filesystem that
supports hard links. For a transfer to another trusted checkout of the same commit, copy the complete release directory including hidden files with hard links preserved (for example via tar or `rsync -aH`). Use a fresh destination and the same release tags. Compare the digest printed by `sign` to the independently retained digest from the builder before approving. To return signatures, transfer the signed APKs, AABs, their checksums and both `.verified/signing` and `.verified/signed-batch` without replacing the builder’s QA receipts. Keep release directories private. Local receipts detect stale or changed inputs and assume trusted builders and storage. An interrupted job runs
again. Completed jobs are reused only if the plan, hashes and linked files
match. A changed commit or configuration requires a fresh timestamp.
Investigate mismatched files before proceeding.

## Resume QA and reproduction

Repeat `prepare` to finish outstanding work. For separate scheduled steps use `package` to build just the signing inputs, then `qa` and `reproduce` against those inputs. The QA receipt and one receipt per reproduced file bind to the SHA-256 of the entire unsigned manifest, including the release plan. Missing work can resume. Mismatched proofs stop the run. Both GitHub drafts and Play uploads (individual and paired) revalidate these receipts and the signing approval before access to either service.

The default byte comparison covers the two F-Droid APKs when the previous calendar month's Stable tag is available, matches its version file and is an ancestor in a complete checkout. Only changes to ordinary application sources, resources, selected assets, documentation, release notes and the version stamp qualify for this smaller run. Build rules, wrappers, scripts, workflows, unrecognized paths, missing tags, shallow history or uncertain ancestry select all eight. Use `prepare --full-rebuild` or `package --full-rebuild` at the start to require all eight explicitly. The scope is frozen in `release.json` before building.

To resume just the independent rebuilds:

```sh
python3 scripts/release.py reproduce
```

This extracts the same commit again and rebuilds outstanding targets in a new directory with the Gradle build cache disabled. It compares each unsigned file against the prepared SHA-256 list and stops on a mismatch. The source archives and SBOMs are covered by the preparation checksums. The separate [F-Droid verification](fdroid.md) checks the developer-signed reference APK against an independently built package.

AGP includes R8 diagnostics in Play bundles. The Play release tasks omit the elapsed build time and worker count from that report before packaging. The R8 version, options, optimization statistics and DEX checksums remain available. The archive check rejects bundles containing either runtime metric. The comparison covers every byte, including the remaining metadata.

## Sign over a low-bandwidth connection

Once signing inputs are ready, choose the mobile or local signing route. For mobile signing use the trusted build checkout with JDK 21 on PATH for the signing bridge, Android SDK 36, the existing Play upload certificate manifest, and a Python interpreter with ykman. The build itself still uses JDK 17. On the builder run

```sh
export PLEKTRA_YKMAN_PYTHON=/absolute/path/to/ykman/python
python3 scripts/mobile-sign.py prepare --ssh-target ACCOUNT@HOST
```

Use the SSH address reachable from the signing machine. If an existing automation login needs to run as the owner of the checkout, add `--run-as OWNER` (requires preconfigured noninteractive sudo). The tool grants no additional access. It prints a command pinned to the starter SHA-256. Transfer that command through a trusted channel. Run it in a local terminal on the signing machine with Bash, SSH, OpenSSL, shasum and ykman installed. Append `--check` to test the complete request stream without accessing a device. Only the small starter, job data and signatures cross SSH. The starter contains a release-specific plan and connection details. Keep it private.

The builder opens all eight signing sessions before approval. The client checks every request against the plan, allowing only the fresh JDK CMS timestamp to vary. Check the commit, unsigned manifest digest and pending targets. Approve once. Enter the PIN once per run when requested. Each slot still enforces its own PIN and touch policy. A PIN failure aborts immediately. The PIN stays in the client process and the batch clears its reference on exit. The client verifies each returned signature against its pinned certificate. Disconnect the key when prompted.

The desktop completes verification independently of SSH. Inspect `.verified/mobile-verification.log` for success and run `release.py drafts` once QA and reproduction have finished. On interruption, rerun the same pinned command. Completed signatures are checked and reused. Incomplete files stay in private staging. The checkout caches successful signature and payload checks under its Git directory, bound to the release plan, unsigned hash, exact signed bytes and signer identity. After a transfer, a checkout without that local cache performs the checks again. Both delivery routes require the completed signed batch and matching checksums.

Run `python3 scripts/tests/mobile_integration.py` with cryptography, JDK 21 and the SDK to exercise both signing formats, interruption after the first response, recovery, payload comparison and cache invalidation with temporary test keys.

## Approve local signing

Use the established local APK ceremony files and Play upload manifest. Install
OpenSSL, ykman, pkcs11-tool and YKCS11. Standard Linux library directories and
both Homebrew prefixes are searched. For another location export
`PLEKTRA_YKCS11_LIBRARY` with the trusted absolute library path without spaces.
Set `PLEKTRA_YKMAN_PYTHON` to an interpreter with ykman, yubikit and cryptography
if the invoking Python lacks them.

```sh
python3 scripts/release.py sign
```

Review the eight signing targets and checksum list in your terminal. One
approval covers the batch. Before each signature the helper makes a private
read-only copy, verifies its SHA-256 against the approved list and uses that
same copy for payload comparison. Device interaction remains separate. All pending
Nightly APKs share one hidden PIN prompt through the existing pipe-based
signer. Other signatures retain their own prompts. Confirm every requested
physical touch. A failure stops the batch without automatic PIN retries. Resolve the
cause before repeating the command. Existing outputs must match the signing approval for these inputs and pass signature and
payload verification before reuse. If a signed bundle exists but its
`.aab.sha256` file is missing, repeat `sign`. After verifying the bundle the
helper creates the missing checksum without signing again. Conflicting
checksums stop the run. Preview commands leave files unchanged.
The signed F-Droid APK goes into the channel’s `github/` directory. Its unsigned input is preserved. Both signers use `--alignment-preserved true`. This keeps the original ZIP headers so F-Droid can transfer the signature to its own rebuild. The local verifier rejects a changed F-Droid ZIP layout even when all extracted files match.

## Preview and create GitHub drafts

Keep Git signing separate. Arrange for both reviewed tags to exist on
`pkb-rocks/plektra` at the prepared commit before execution. Use an authenticated
GitHub CLI with `gh api --paginate --slurp` support, push access to see all
drafts and permission to create releases. Keep the checkout clean and save the
two reviewed UTF-8 Markdown files outside it. Each file becomes the body of
its own release.

```sh
drafts() {
  python3 scripts/release.py drafts \
    --stable-notes "$HOME/releases/stable.md" \
    --nightly-notes "$HOME/releases/nightly.md" "$@"
}
drafts
```

The local preview repeats signature, payload and checksum verification.
Standard output contains one JSON document. Diagnostics go to standard error.
Review both entries in `plans`, including the tags, commit, Markdown and eight
files per channel. The single `approval` value binds both plans, including
the original Markdown hashes and ordered asset checksums. The Full APK
comes first, followed by NoAccessibility, the F-Droid reference APK, the source archive, three SBOMs and
`SHA256SUMS.txt`. Omitting both notes options retains the local file listing.
Play bundles stay local. After review, replace the
placeholder with the 64-character `approval` value from that preview.

```sh
approval='<reviewed GitHub approval hash>'
drafts --execute "$approval"
```

A changed plan requires a new preview and approval. The command checks the
hash before contacting GitHub.

Execution checks both remote [tag references](https://docs.github.com/en/rest/git/refs)
and resolves [annotated tags](https://docs.github.com/en/rest/git/tags) to commits.
GitHub ignores `target_commitish` for existing tags. The command checks each
tag against the prepared SHA and passes that SHA on [draft creation](https://docs.github.com/en/rest/releases/releases).
It never writes refs, modifies a release or publishes. Nightly is marked as a
prerelease. Avoid concurrent runs, edits, tag changes and publication during
uploads. GitHub has no atomic check covering both tag resolution and upload.

If interrupted, repeat `drafts --execute "$approval"` with the same files and checkout.
Keep each channel’s `github/github-draft.json` local. It records the created
release ID and a hash of the plan. A matching name alone cannot authorize
resumption. If creation succeeded but its response or receipt was lost,
inspect the draft manually. The helper will refuse to adopt it.

Existing [release assets](https://docs.github.com/en/rest/releases/assets) must
match by name, uploaded state, byte count and SHA-256. A lost upload response
is safe to reconcile on the next run. Unexpected files, changed notes, a
missing digest or an incomplete GitHub `starter` asset require manual
resolution. No file is replaced or deleted. Wait for verification of both
complete lists before reviewing the drafts in GitHub.

The older local `--publish` options now stop with a migration message.
The manual Stable and Nightly APK workflows generate unsigned CI artifacts
only. They cannot supply the local preparation receipts.

Use the separate Play procedure in [Releasing](releasing.md). The maintainer
alone publishes GitHub releases and submits Play releases for review or
distribution.
