# Android checks

`test-topics.json` groups JVM, Robolectric and instrumented test classes by topic.
New classes do not need a catalog entry: unassigned unit tests run automatically
in `unsorted` (»Aufräumbedarf«). The catalog check lists unassigned classes and
their count so maintainers can sort them later. Test failures still fail CI.
Duplicate and stale assignments remain errors; the full-mode shard plan must cover
every curated topic plus `unsorted` exactly once. The source set determines
execution. Names such as `E2E` or `DeviceBehavior` do not imply a device test.

```sh
python3 scripts/ci-workflows.py check
python3 scripts/ci-tests.py check
python3 -m unittest discover -s scripts/tests
python3 scripts/ci-paths.py origin/main --event pull_request
python3 scripts/ci-tests.py run --topic keys-modifiers
```

## Public LM bundles and mandatory model tests

Nine unit tests exercise the published ONNX language models. The v4 catalog
lists nine single-language packages from v4 and the eight bilingual packages
from v3. Each download uses the URL and checksum of its own release. The tests
run in `OnnxBundleContractTest`, `MultiLanguageOnnxLmRerankerTest`,
`StatelessWordScorerTest`. `scripts/ci-lm-bundles.py` resolves and SHA-256-verifies
all bundles declared in `app/src/main/assets/common/model_catalog.json`:

- If `PLEKTRA_LM_BUNDLES_DIR` is set, it verifies every `.zip` and `.zip.sha256`
  against the catalog in-place (fail-closed, no network).
- Otherwise it caches and downloads missing bundles into
  `${XDG_CACHE_HOME:-~/.cache}/plektra/lm-bundles/<releaseTag>`, verifying exact
  byte size and SHA-256 before moving files into place.

Run the mandatory model checks locally

```sh
PLEKTRA_LM_BUNDLES_DIR=$(python3 scripts/ci-lm-bundles.py) \
  python3 scripts/ci-tests.py run --topic suggestions --require-v3-models
```

The existing `--require-v3-models` option keeps its name for compatibility. It
requires all nine tests to pass without skips. The bundle contract installs all
17 packages and tests predictions, corrections and eviction in one run.

## PR and main checks

Normal feature-branch pushes do not trigger `Android CI` (`pull_request`,
`push` to `main`, and `workflow_dispatch` only).

`preflight` checks workflow security guards (`ci-workflows.py`: read-only top-level
`permissions:`, full 40-char commit SHA pinning on external `uses:`, and no
`${{ ... }}` template interpolation inside `run:` scripts, rejecting unsupported
YAML flow collections, tags, and anchors/aliases outside allowlisted
`on:`/`needs:`/`permissions:` syntax), runs the catalog and Python guard tests,
then `scripts/ci-paths.py` conservatively plans the run:

- Only clearly documentation-only changes (Markdown or reStructuredText at the
  repository root or under `docs/`) skip Android work.
- Focused pull requests whose changed files all belong to clear domain packages,
  assets or cataloged tests run only the complete affected topics (plus `unsorted`)
  across parallel matrix shards.
- Pull requests touching unclear, shared-core, resource, manifest, Gradle, CI or
  release paths — as well as pushes to `main` and manual `workflow_dispatch` runs —
  run the full canonical suite across three runtime-balanced parallel shards
  (`ime`, `ui-suggestions`, `core`) with all nine model tests mandatory.
- Pull requests touching model/ONNX/suggestion code or `model_catalog.json` always
  enable the mandatory nine model tests on the `suggestions` shard (using
  `actions/cache` keyed on the catalog SHA-256).

In parallel with `unit-tests`, the `lint` job verifies generated BuildConfig and
merged manifests for all six flavors in Debug and Release (standard and `--fdroid`,
via `scripts/ci-variants.py`) and enforces the existing no-new-error `lintStableDebug`
baseline. Changes to Release sources, R8 rules, ONNX JNI bridges, build/Gradle
configuration or CI machinery additionally build a representative unsigned minified
Stable Release APK and run native alignment and ONNX JNI verification.
`gradle-checks` remains the aggregate required check and rejects any failed or
incomplete job.

## Distribution and local release builds

Standalone helper scripts (`scripts/build-stable-release-unsigned.sh`,
`scripts/build-nightly-release-unsigned.sh`, `scripts/build-play-bundle-unsigned.sh`)
still run unit tests by default. Canonical Stable, Nightly, and Play distribution
artifacts are currently built and signed locally using hardware PIV keys (see
`docs/releasing.md`), while the dispatch workflows remain pinned and input-validated.

`scripts/release.py prepare` and the manually dispatched distribution workflows
(`release.yml`, `debug.yml`, `play.yml`) avoid repeating the full unit suite for
every output package:

1. Verify all twelve variant BuildConfig/manifest contracts. The paired run also checks the F-Droid configuration.
2. Run the canonical `StableDebug` unit suite once with SHA-verified public v3 LM
   bundles and `--require-v3-models`. Require the age CLI interoperability test whenever the full suite or its data-backup group runs.
3. For Nightly, compile `NightlyRelease` and run targeted flavor tests
   (`FlavorBuildConfigTest`, `ImeIdentityTest`, `UpdateCheckerFlavorLogicTest`,
   `SettingsEngineTest`, `TypingTrainingSharingLinkTest`).
4. Build and verify each unsigned APK/AAB with `--skip-unit-tests`, retaining all
   package, manifest, ELF alignment, ONNX JNI, archive, SBOM and `bundletool` checks. Each Play bundle runs the first three flavor test classes against its own Release variant.

## Lint baseline and verification limits

`lint-errors.json` records 1,058 existing Error/Fatal findings from main at
`189e96dde169a723cb23b70c827dd806e656af62`. CI rejects additional findings. Line
movement does not change a finding's identity; its rule, message, source paths,
source line and occurrence count do. Fixed findings may disappear. Warnings stay
visible in HTML and XML reports. Review baseline changes as code; fix new findings
instead of regenerating the baseline to pass a feature.

Instrumented tests may be classified but require a device or emulator and do not run
in this job. Device acceptance covers IME selection, split screen, physical key
sequences, TalkBack and third-party applications. There is no measured line-coverage
claim. Generated contracts do not prove runtime behavior on every flavor, and a
representative R8 build does not replace testing a published package on a device.
