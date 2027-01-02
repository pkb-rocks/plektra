# Security policy

## Reporting a vulnerability

Report suspected security vulnerabilities privately to `pzauner@pastiera.eu`.

Please include:
- The affected Plektra channel, application ID, and version (`rocks.pkb.plektra`, `rocks.pkb.plektra.nightly`, `rocks.pkb.plektra.unsovereign`, or F-Droid build)
- Device model and Android version
- Minimal reproduction steps and expected security impact

Do not open a public GitHub issue or pull request containing exploit details before coordinated disclosure.

## Disclosure and response process

Maintainers aim to acknowledge vulnerability reports within 7 days, confirm reproduction and affected builds, and coordinate public disclosure alongside a fix (or within a mutually agreed timeline, typically up to 90 days for complex fixes). Security fixes are delivered through the normal supported release channels.

## Supported versions

- Current **Stable** releases (`rocks.pkb.plektra`, `rocks.pkb.plektra.unsovereign`, and active F-Droid builds): receive security fixes.
- Current **Nightly** pre-releases (`rocks.pkb.plektra.nightly`, `rocks.pkb.plektra.unsovereign.nightly`): testers should update to the newest nightly or move back to Stable (note different package IDs or signing certificates cannot upgrade in place; export and restore settings via Plektra backup first).
- Superseded versions and legacy Pastiera (`it.palsoftware.pastiera`) builds: unsupported; please upgrade to current Plektra.

## Security-sensitive surfaces

Maintainer review pays extra attention to changes touching:
- IME input handling, Direct Boot storage, and clipboard history (`inputmethod/`, `DirectBootStorage.kt`, `ClipboardHistoryManager.kt`)
- Accessibility integration (`ClicksLauncherButtonAccessibilityService.kt`)
- Backup export/import validation and file providers (`app/src/main/java/rocks/pkb/plektra/backup/`)
- In-app update verification (`app/src/main/java/rocks/pkb/plektra/update/`)
- CI workflows, build scripts, and signing configuration (`.github/workflows/`, `scripts/`, `signing/`)
