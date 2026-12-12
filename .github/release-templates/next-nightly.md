# Plektra Nightly · 26.12

If you installed `26.12-nightly.09.233303Z`, update in place. That build was withdrawn because the keyboard could stop while typing. You can also update directly from `26.11-nightly.15.214704Z`.

## Typing fixes

- Restored the native model interface used when Plektra predicts the next word after a space.
- Kept the hardware keyboard bar at a steady height when suggestions run out, including after digits, punctuation and SYM chords. Empty slots clear their previous actions.
- Kept the Fn/Ctrl and Alt indicators separate and clear of Android’s navigation controls. The new key sizes and Slim layout remain available.
- Reduced the work needed for the first long-word spelling lookup.

## New since the November Nightly

- **Suggestions and correction.** The direct APKs include the offline R05a model for German and English. Other languages keep their existing prediction path. Personalization and the add-word button have separate controls. Accepting a suggestion refreshes the next words immediately.
- **[Typing training](https://pkb.rocks/settings/advanced.typing_training).** Open Settings → Advanced → Typing training to practice and calibrate. Sharing a session is optional and requires consent on this installation.
- **Everyday input.** Snippets support date, time and clipboard placeholders. The Romanian dictionary can be imported and custom variations survive layout overrides.
- **Appearance and hardware.** Compact and two-pane settings, release reminders and a Titan 2 Elite option to keep the keyboard backlight on with the display.

## Installation

The direct APKs require Android 10 or later on ARM64. Choose **Full** for Clicks launcher-button interception or **No accessibility** to omit that service. Both support TalkBack. They share the package `rocks.pkb.plektra.nightly` and replace each other.

[Getting started](https://github.com/pkb-rocks/plektra/blob/main/docs/getting-started.md) · [Release channels](https://github.com/pkb-rocks/plektra/blob/main/docs/releasing.md)
