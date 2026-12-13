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

Before preparation, `check` prints the plan without building. Afterwards it validates the commit, build commands and unsigned checksums. The release tools reject the withdrawn Nightly, downgrades against the reference recipes and reused codes on a different commit.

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

The pair runs one full StableDebug suite with the [nine public model tests](../ci/README.md#public-v3-lm-bundles-and-mandatory-model-tests) and age interoperability. The first run downloads and verifies the eight model bundles unless PLEKTRA_LM_BUNDLES_DIR points at an existing local collection. Generated manifests and build flags cover every flavor. NightlyRelease and both Play releases also exercise their channel-specific code.
The helpers check package, version, debuggability, accessibility service,
signature absence and embedded SBOM. APK checks include native alignment
and Nightly JNI constructors. Play uses bundletool validation. Builds pin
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
supports hard links, and keep the receipts local. An interrupted job runs
again. Completed jobs are reused only if the plan, hashes and linked files
match. A changed commit or configuration requires a fresh timestamp.
Investigate mismatched files before proceeding.

## Rebuild independently

```sh
python3 scripts/release.py reproduce
```

This extracts the same commit again and rebuilds all six APKs and both AABs in a new directory with the Gradle build cache disabled. It compares each unsigned file against the prepared SHA-256 list and stops on a mismatch. The source archives and SBOMs are covered by the preparation checksums. The separate [F-Droid verification](fdroid.md) checks the developer-signed reference APK against an independently built package.

AGP includes R8 diagnostics in Play bundles. The Play release tasks omit the elapsed build time and worker count from that report before packaging. The R8 version, options, optimization statistics and DEX checksums remain available. The archive check rejects bundles containing either runtime metric. The comparison covers every byte, including the remaining metadata.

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
cause before repeating the command. Existing outputs must pass signature and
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
