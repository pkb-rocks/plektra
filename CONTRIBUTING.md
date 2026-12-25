# Contributing to Plektra

Thank you for helping improve Plektra. Before opening a pull request, please review the guides below and keep changes focused, verifiable, and safe for physical-keyboard users.

Plektra is licensed under the [GNU General Public License v3.0](LICENSE).

## Getting started

- Setup, JDK/SDK requirements, and local Gradle tasks: [docs/development.md](docs/development.md)
- UI, layout, and keyboard design conventions: [docs/design-guidelines.md](docs/design-guidelines.md)
- CI test topics, Python guards, and lint baseline: [ci/README.md](ci/README.md)
- Release channels and signing architecture: [docs/releasing.md](docs/releasing.md)
- Security reporting (never post vulnerabilities publicly): [SECURITY.md](SECURITY.md)

## Required checks before opening a PR

Run the fast Python guards (no Android build required):

```sh
python3 scripts/ci-workflows.py check
python3 scripts/ci-tests.py check
python3 -m unittest discover -s scripts/tests
```

When changing Kotlin, Java, resources, or build configuration, also run the representative Android suite and lint check:

```sh
./gradlew :app:testStableDebugUnitTest
./gradlew :app:lintStableDebug
python3 scripts/check-lint.py app/build/reports/lint-results-stableDebug.xml
```

CI enforces `ci/lint-errors.json` so PRs must not introduce new lint Error/Fatal findings. Do not regenerate the lint baseline instead of fixing new findings.

## Checklists for common changes

### Strings and localization

Plektra maintains 11 string resource directories under `app/src/main/res/`:

`values`, `values-de`, `values-el`, `values-es`, `values-fr`, `values-hy`, `values-it`, `values-pl`, `values-ru`, `values-uk`, `values-vi`.

When adding or modifying user-facing strings:
- Add corresponding entries (or intentional fallback handling) across all 11 resource directories.
- Escape apostrophes (`\'`) and verify valid XML across every modified `strings.xml`.

### Settings and backup compatibility

When adding, renaming, or removing persisted preferences or exported backup items:
- Update the backup contract and validation rules under `app/src/main/java/rocks/pkb/plektra/backup/` (`BackupContract.kt`, `BackupPreferencePolicy.kt`, `BackupManager.kt`) and their unit tests.
- Avoid silently breaking restore from older backups.

### Security-sensitive and privileged code

Changes to any of the following surfaces require extra scrutiny, negative tests where practical, and explicit maintainer review:
- IME input, Direct Boot storage, or clipboard handling (`inputmethod/`, `DirectBootStorage.kt`, `ClipboardHistoryManager.kt`)
- Accessibility integration (`ClicksLauncherButtonAccessibilityService.kt`)
- Backup/restore archive parsing (`app/src/main/java/rocks/pkb/plektra/backup/`)
- Self-updater version/signature verification (`app/src/main/java/rocks/pkb/plektra/update/`)
- CI workflows, CI Python guards, and signing docs/config (`.github/workflows/`, `scripts/ci-*.py`, `signing/`)

New unit test classes do not need a manual entry in `ci/test-topics.json` (`unsorted` picks them up automatically), or you may place them in the appropriate topic and verify with `python3 scripts/ci-tests.py check`.

### Device vs JVM verification

Unit tests run on the JVM / Robolectric and cannot prove physical-keyboard hardware events, IME switching, Direct Boot unlock transitions, or Accessibility behavior on real hardware. In your PR description, state explicitly what was verified on a real device (device model, Android version, and flavor) versus JVM tests only.
