# Permissions and consent

These rules apply to every Plektra channel, including direct downloads, Nightly and Google Play. Keep a feature usable without its optional extras. Ask at the action that needs access. Opening a page, following a link, restoring settings and updating the app must never grant access or launch a permission prompt.

## Choose the smallest interaction

1. **Expected local work** needs a short explanation where it matters. For example, tell people what a practice exercise records before they start. Use the Android picker to let them choose a folder.
2. **Access controlled by Android or another service** needs a clear action and the existing permission flow. Check the current grant first. Explain the benefit before asking if the scope might surprise someone. Refresh on return. A declined request must leave ordinary typing available.
3. **A sensitive use that needs its own decision** requires a visible, specific explanation and an affirmative choice before access. This includes each purpose of the accessibility service, sending dictation audio to a provider, and sharing practice data. If Android also requires permission, check both. An enabled service or microphone alone cannot authorize a new use.

Explain related actions together when the purpose, data and recipients match. Editing text with Command and launching apps outside an editor have different scopes. A person can choose either independently.

## Write for the person holding the keyboard

Use plain English and personal German (»du«). Lead with what the feature does. Say what Plektra receives, when, why, who else gets it, and any surprising limits. Aim for two to four short sentences. Give the actions clear names such as »Erlauben« and »Jetzt nicht«. Use »Zustimmen und Einstellungen öffnen« only if Android settings really follow. Back, dismissal and silence mean no change.

- **A voluntary action** – »Über neue Versionen informieren« / »Notify me about updates«.
- **Sending audio** – »Plektra sendet deine Aufnahme und den API-Schlüssel zur Texterkennung an OpenRouter. OpenRouter kann die Aufnahme an den Anbieter des gewählten Modells weitergeben.«
- **Background scope** – »Android can send key presses from all physical keyboards, including in password fields.« Explain what the specific filter does with those events and whether it stores or sends them.

Keep the decision separate from unrelated terms and from the privacy policy. Do not promise that the entire app works offline when describing a local filter.

## Implement a feature

Use the shared components in `app/src/main/java/rocks/pkb/plektra`.

- Use `PermissionExplanation` for context before a system request. Check the real state on resume with `RefreshPermissionsOnResume`. The tutorial offers update notifications on its welcome and release pages only when GitHub checks and reminders are enabled and notifications are missing. The button is optional. Notification permission applies to the whole app.
- For an independent decision, add a `ConsentPurpose` with its title, disclosure and stable installation-local marker. Use `ConsentRow` in settings or `ConsentDialog` at the point of use. Keep the existing Android or provider request separate. If saving fails, stop and show the error.
- Check the decision at the boundary that performs the work. On withdrawal stop the affected work, including active filters and held keys. Keep other uses intact. Never depend on a hidden control for enforcement.
- Register a stable [settings link](settings-links.md), its visibility and fallback, and a row in `permissionStatuses` in `PermissionsOverview.kt`. Use the same ID in search and navigation. Keep an existing grant reachable for withdrawal even after a provider change or removal of an upload destination. The overview is under **About › Privacy & legal › Permissions & consent**.
- Keep feature preferences in the backup contract. Keep grants out of Plektra exports, Android backup and device transfer. Do not log keys, recordings, credentials or samples.

| Use | Where to manage it | Boundary |
| --- | --- | --- |
| Clicks buttons | `clicks.buttons.key_filter` | Remap matching Clicks controls |
| Command editing | `custom_input_styles.mac_command_access` | Standard external keyboards in an active Plektra editor |
| QuickLauncher | `quick_launcher.key_filter` | Meta shortcuts and optional taps, including outside editors |
| Cloud dictation | `speech.openai_audio`, `speech.openrouter_audio` | Check the selected recipient and microphone before recording. Live audio starts during speech |
| Practice sharing | `advanced.typing_training` | A deliberate share action sends pending sessions only in builds with a destination |
| Android permissions | `clicks.bluetooth`, `advanced.notifications`, `speech.provider` | Bluetooth device status, notifications and microphone. Android manages revocation |

Builds without the accessibility service omit its controls. Play builds omit GitHub checks and the training upload destination. The same disclosure and withdrawal rules apply wherever a capability is present.

## Updates and migration

Version the scope of access. Keep the same grant across app releases, wording fixes, translations, layout changes and new shortcuts within an agreed purpose. A new purpose, recipient or materially wider access needs a separate decision before that use starts. Keep the old use working. Never infer a decision from a feature toggle, installed version or Android service state.

- `mac-key-filter-consent-v1` covers editing only. `launcher-key-filter-consent-v1` covers the launcher. The earlier combined `mac-key-filter-consent-v2` explicitly covered both. Read it without rewriting it. On withdrawal preserve the other purpose before removing the combined marker.
- `clicks-key-filter-consent-v1` is independent. The service requests events only while a permitted use is active. The Android service switch can remain enabled.
- `dictation-openai-v1` and `dictation-openrouter-v1` never imply each other. A saved API key is not permission to transmit audio.
- Keep the existing training decision in `typing_training_local` via `TypingTrainingConsent`. An old exportable value cannot prove a local choice. Withdrawing stops future sharing. It cannot recall data already sent.

## Google Play and release review

Follow the [User Data policy](https://support.google.com/googleplay/android-developer/answer/10144311?hl=en) and [policy on sensitive permissions and APIs](https://support.google.com/googleplay/android-developer/answer/16558241?hl=en). Where required, disclose access, use and sharing prominently in the normal flow immediately before requesting consent or permission. Obtain affirmative consent before access. A privacy link alone is insufficient.

Plektra is a general keyboard. Follow the [AccessibilityService API policy](https://support.google.com/googleplay/android-developer/answer/10964491?hl=en) for apps that are not accessibility tools. When the use changes, update the [declaration and review video](play-accessibility.md), store listing and [Data safety assessment](play-data-safety.md) for each Play package. The short copy target, shared components, per-purpose controls and consistent treatment across distribution channels are Plektra design decisions.

## Pull request checklist

- [ ] Describe data, recipients, trigger, retention, withdrawal and exactly what changes for existing users.
- [ ] Add German and English copy, a searchable stable link, a visible fallback and overview status.
- [ ] Test fresh install, existing grants, denial, Back, recreation, permission changes and independent withdrawal. Prove no work starts before authorization.
- [ ] Test upgrade and backup boundaries. Cover enabled and disabled Android services, absent capabilities and provider changes as applicable.
- [ ] Run the relevant feature tests plus `ConsentFlowTest`, `SupportAndRecorderTest`, `AccessibilitySettingsLauncherTest` and settings link tests across affected variants. Use synthetic data.
- [ ] Update both privacy documents and Play materials where the actual data flow changes.
