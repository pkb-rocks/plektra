# Plektra and Plektra Nightly privacy policy

Effective for version 26.12. [Deutsch](privacy.de.md)

Plektra is a keyboard for Android. You can type without an account or a connection to a server. Patrick Zauner maintains Plektra and Plektra Nightly. For privacy questions or requests, email [pzauner@pkb.rocks](mailto:pzauner@pkb.rocks). The app also lists the contact details under About.

## Typing on your device

Plektra receives what you type and may read text near the cursor, the selection and information about the active input field. It uses this information to insert or edit text, suggest words and apply corrections. The app you type into receives the resulting input. Its own privacy practices apply there.

The dictionaries and optional language models run on the device. Plektra does not send what you type to a prediction server. If you enable learning, it can store words, counts and sequences locally. The app can also store shortcuts, text expansions, notes, layouts, images you select and settings for specific apps. It uses information about installed apps to show launch targets and apply your choices.

If you use clipboard history, Plektra stores copied text locally. Ordinary entries expire according to your selected retention period. Pinned entries and entries with no time limit remain until removed. Items identified as sensitive expire after the separate sensitive-item interval, between one and 120 minutes. An app may fail to flag sensitive text. Avoid copying anything you do not want stored.

## Hardware keyboards and optional accessibility access

For hardware features, Plektra reads connected input device information and key events. If you grant Bluetooth access, it can communicate with a compatible keyboard to read its status, save device settings and apply your changes.

Full builds include an optional Android accessibility service for Clicks Power Keyboard shortcuts and for Meta (⌘ Command) shortcuts. You decide separately about Clicks buttons, editing and QuickLauncher. Enabled launcher shortcuts and optional Meta taps work on built-in and external physical keyboards even outside text fields. Mac editing shortcuts on standard external keyboards apply only while editing text with Plektra. With your agreement and Android permission, Android can send the service press and release events from any keyboard across apps, including in password fields. Key codes, modifiers, timing and device information can reveal what you type. The service checks the keyboard and assignments locally. It runs configured actions or passes remapped keys and combinations to the active Plektra keyboard. It leaves other events alone. It does not read screen contents, store a key history or send key events to a server. Forwarded events enter normal keyboard processing, including local learning and the practice recorder if you start a training exercise.

Under **About › Privacy & legal › Permissions & consent** you can review each choice and open its settings. Your choice is stored for this installation. You can withdraw consent for Clicks under **Special buttons** or for Meta under **Keyboards & Devices › External keyboards** or switch the service off in Android Accessibility. Typing remains available.

## Optional network features

- **Downloads and updates.** To display release information or available languages and layouts, Plektra requests files from pkb.rocks and GitHub. Downloading a language model is your choice. Direct builds may also check GitHub for app updates. These connections reveal your IP address, the requested resource and ordinary connection metadata to the host. See the [GitHub privacy statement](https://docs.github.com/en/site-policy/privacy-policies/github-general-privacy-statement).
- **Voice input.** If you approve cloud dictation for the selected provider and grant microphone access, the recording goes over an encrypted connection to OpenAI or OpenRouter for transcription. A live session sends audio as you speak. The request can include the language, selected model and your provider credential. OpenRouter may forward audio to the model provider. Checking a credential or loading a model list also contacts the provider. Saved API keys are encrypted using Android Keystore and excluded from Android backup. You can remove them in speech settings. Provider storage depends on the service, model and account. See [OpenAI data controls](https://platform.openai.com/docs/guides/your-data) and [OpenRouter data handling](https://openrouter.ai/docs/guides/privacy/data-collection). Switching to another keyboard for dictation gives that app access to the editor under its own policy.
- **Typing training.** Starting an exercise records the practice text, edits, input events, timing and keyboard configuration locally. You can delete or export sessions from typing training. Google Play builds of this version do not include an upload destination. Where sharing is available, a separate agreement lets Plektra upload stored sessions, including earlier ones, to plektra.pkb.rocks to improve keyboard input. Plektra encrypts each session for the maintainer before upload. The server receives encrypted data, session hashes, app version and connection information. The maintainer can decrypt the sessions. You can decline sharing and keep practising locally.

## Keeping and deleting data

You can remove local items using the relevant feature or clear the app’s storage in Android to remove the entire local copy. Disabling a feature does not necessarily erase previously saved information. Android may back up preferences, custom layouts, dictionary entries and theme images according to your device settings. Files you explicitly export or share go to the app, folder or service you choose. Manage backups and exported copies separately.

Deleting a session locally does not recall a copy already shared. For a shared training session, contact the maintainer with the session identifier if available. The receiving service does not provide an automatic expiry date. Request deletion separately for data held by a voice provider or a third-party app. Never send passwords, API keys or real typing samples in a support request.

You can contact the maintainer to ask about access, correction, erasure, restriction or portability of data held about you, to object to processing or to withdraw consent. You may also contact a data protection authority. Withdrawal applies to future processing.
