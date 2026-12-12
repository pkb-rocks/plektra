# Local Stable and Nightly preparation

Run from the root of a clean release checkout on Linux or macOS. Use a single
UTC timestamp for all stages. This entry point handles monthly versions, with
one Stable and one Nightly from the same commit.

## Inspect the plan

```sh
version=$(date -u +%y.%m)
stamp=$(date -u +%Y%m%d.%H%M%S)
python3 scripts/release.py check "$version" --timestamp "$stamp"
```

Choose the matching UTC month. For a reproducible plan example use
`version=26.12` and `stamp=20261212.120000`. This yields `v26.12` (26120000) and
`nightly/v26.12-nightly.12.120000Z` (1797076800). Nightly values come from
`nightly-version.sh`. Pick a fresh timestamp for a real release.
The plan rejects the withdrawn 9 December Nightly, downgrades against the
F-Droid recipes, reuse of a code on another commit and codes outside
1–2,100,000,000.

Before preparation, `check` prints the eight build commands without running
them or checking installed tools. After preparation it also checks the source
revision and the complete unsigned checksum list. It never signs or uploads.

Use Python 3.11.4+ with tar extraction filters, Bash, Git, JDK 21 on PATH (align JAVA_HOME if set), Android
SDK 36 with Build Tools 36.0.0 and latest command-line tools, and bundletool
at `~/.local/share/agent-tools/android/bundletool.jar`. SDK discovery uses
ANDROID_SDK_ROOT, then ANDROID_HOME, then `~/Android/Sdk` on Linux or
`~/Library/Android/sdk` on macOS. Use a dedicated checkout with private local
files excluded from Git status. Avoid simultaneous builds in that checkout.

## Prepare and review

```sh
python3 scripts/release.py prepare "$version" --timestamp "$stamp"
python3 scripts/release.py check "$version" --timestamp "$stamp"
```

The new directory `release/<nightly-version>/` contains the commit and
versions, unsigned checksums and two channel directories, each with

- `github/` for Full and NoAccessibility APKs, extracted SBOMs and source archive
- `play/` for the Full AAB
- `fdroid/` for the unsigned Full comparison APK only

Preparation extracts the pinned commit with `git archive` into a temporary
directory for the build. Ignored assets, generated outputs and local SDK
properties stay in the original checkout. Set ANDROID_HOME or ANDROID_SDK_ROOT
if the SDK is outside the standard location. Each build explicitly sets and
checks the commit and clean state in generated BuildConfig.

Each build runs its unit suite with explicit unsigned and F-Droid flags.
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

## Approve local signing

Use the established local APK ceremony files and Play upload manifest. Install
OpenSSL, ykman, pkcs11-tool and YKCS11. Standard Linux library directories and
both Homebrew prefixes are searched. For another location export
`PLEKTRA_YKCS11_LIBRARY` with the trusted absolute library path without spaces.
Set `PLEKTRA_YKMAN_PYTHON` to an interpreter with ykman, yubikit and cryptography
if the invoking Python lacks them.

```sh
python3 scripts/release.py sign "$version" --timestamp "$stamp"
```

Review the six signing targets and checksum list in your terminal. One
approval covers the batch. Before each signature the helper makes a private
read-only copy, verifies its SHA-256 against the approved list and uses that
same copy for payload comparison. Device interaction remains separate. Both pending
Nightly APKs share one hidden PIN prompt through the existing pipe-based
signer. Other signatures retain their own prompts. Confirm every requested
physical touch. A failure stops the batch without automatic PIN retries. Resolve the
cause before repeating the command. Existing outputs must pass signature and
payload verification before reuse. If a signed bundle exists but its
`.aab.sha256` file is missing, repeat `sign`. After verifying the bundle the
helper creates the missing checksum without signing again. Conflicting
checksums stop the run. Preview commands leave files unchanged.
F-Droid APKs remain unsigned.

## Preview and create GitHub drafts

Keep Git signing separate. Arrange for both reviewed tags to exist on
`pkb-rocks/plektra` at the prepared commit before execution. Use an authenticated
GitHub CLI with `gh api --paginate --slurp` support, push access to see all
drafts and permission to create releases. Keep the checkout clean and save the
two reviewed UTF-8 Markdown files outside it. Each file becomes the body of
its own release.

```sh
drafts() {
  python3 scripts/release.py drafts "$version" --timestamp "$stamp" \
    --stable-notes "$HOME/releases/stable.md" \
    --nightly-notes "$HOME/releases/nightly.md" "$@"
}
drafts
```

The local preview repeats signature, payload and checksum verification.
Standard output contains one JSON document. Diagnostics go to standard error.
Review both entries in `plans`, including the tags, commit, Markdown and six
files per channel. The single `approval` value binds both plans, including
the original Markdown hashes and ordered asset checksums. The Full APK
comes first, followed by NoAccessibility, the source archive, both SBOMs and
`SHA256SUMS.txt`. Omitting both notes options retains the local file listing.
Play bundles and F-Droid APKs stay out of GitHub. After review, replace the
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
