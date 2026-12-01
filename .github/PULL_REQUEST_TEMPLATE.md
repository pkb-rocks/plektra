## Summary

<!-- Explain what this change does and why. Link any related issue or discussion. -->

Fixes / relates to:

## Areas touched

- [ ] Keyboard / IME / key mapping
- [ ] Security-sensitive surface (clipboard, Direct Boot, Accessibility service, backup/restore, updater, or CI workflows)
- [ ] User-facing strings (`values*` across all 11 `strings.xml` locales, apostrophes escaped)
- [ ] Persisted preferences / backup schema (`BackupContract` updated)

## Verification

<!-- State clearly what ran in JVM unit tests and what (if anything) was tested on a physical device. -->

- [ ] `python3 scripts/ci-workflows.py check`
- [ ] `python3 scripts/ci-tests.py check`
- [ ] `python3 -m unittest discover -s scripts/tests`
- [ ] `./gradlew :app:testStableDebugUnitTest`
- [ ] `./gradlew :app:lintStableDebug` and `python3 scripts/check-lint.py app/build/reports/lint-results-stableDebug.xml`
- Device verification (model, Android version, build flavor, or "JVM / Python checks only"):

## Scope hygiene

- [ ] No unrelated edits, signing-key changes, or regenerated lint baseline (`ci/lint-errors.json`)
