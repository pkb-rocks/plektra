# Development

Follow the [permissions and consent guide](consent.md) for every feature that requests access or changes how data is used. Its review checklist applies to all builds.

## Requirements

- JDK 17
- Android SDK for compile SDK 36
- Android platform tools for device installation

## Common checks

```sh
./gradlew :app:testStableDebugUnitTest
./gradlew :app:testNightlyDebugUnitTest
./gradlew :app:assemblePlayStableDebug :app:assemblePlayNightlyDebug
```

Build a Nightly debug APK and install it on a connected device with the project wrapper. This is the install path for every device:

```sh
scripts/build-nightly-debug.sh --install --backup --device <serial>
```

The wrapper backs up the installed app, replaces the APK and selects Plektra as keyboard again; app data stay in place. The version comes from the UTC build time (CalVer `YY.MM`, epoch seconds as version code), so a fresh build installs over every older Nightly. Plain `./gradlew` debug builds derive their version the same way.

When Android refuses the update with `INSTALL_FAILED_UPDATE_INCOMPATIBLE` (installed app signed with another key) or `INSTALL_FAILED_VERSION_DOWNGRADE`, replace `--backup` with `--reinstall`. Running `adb uninstall` yourself deletes the app data without a backup. Speech keys, backup and restore are described in the [README](../README.md#build-and-contribute).

The Kotlin namespace is `rocks.pkb.plektra`. The four app identities and their update behaviour are defined in `app/build.gradle.kts`.

Screens and keyboard controls follow the [design guidelines](design-guidelines.md), which also list the data-driven defaults a device build extends. The keyboard bar's two styles and the rules for their light guides are in [keyboard bar styles](keyboard-bar-shell.md).

## Uyghur layout

The bundled `uyghur` layout uses Arabic-script Uyghur (`ug`, `ug_CN`). Settings → Input Languages offers every language with a bundled layout, with or without a dictionary. The layout does not translate the app interface. The software keyboard shows the Uyghur letters in place of the QWERTY labels. Automatic capitalization is disabled for layouts with no cased letters so it cannot select an extra letter at the beginning of a sentence. A field that asks for all caps gets Caps Lock back after switching to a cased layout. Manual Shift and Caps Lock the user turned on remain available.

The normal letter positions follow the [Microsoft Uyghur computer layout](https://learn.microsoft.com/en-us/globalization/keyboards/kbdughr1.html):

```text
Q=چ W=ۋ E=ې R=ر T=ت Y=ي U=ۇ I=ڭ O=و P=پ
A=ھ S=س D=د F=ا G=ە H=ى J=ق K=ك L=ل
Z=ز X=ش C=غ V=ۈ B=ب N=ن M=م
```

| Key | Shift output |
| --- | --- |
| D | ژ |
| F | ف |
| G | گ |
| H | خ |
| J | ج |
| K | ۆ |
| L | لا (two Unicode letters) |

Compact-keyboard additions use **Shift+M → ئ**, **Alt+N → ،**, **Alt+V → ؟**, **Alt+J → ؛**. Shift+J retains the standard `ج`; Shift+N, Shift+V and Shift+X produce `ن`, `ۈ` and `ش`. Type `ئ` explicitly; this layout does not insert it automatically before vowels. Repeated presses enter repeated letters; there is no multi-tap cycling.

The optional `alt` field in a layout's key mapping overrides that key's device Alt output only while the layout is active. Switching to another layout restores its own Alt mappings. These overrides also apply to sticky Alt, the software Alt layer and the Alt long-press mode.

On a full keyboard, `/` produces `ئ`, Shift+`/` produces `؟`, comma produces `،`, and semicolon produces `؛` (Shift gives `:`). Period, hyphen and Shift+1 retain `.`, `-` and `!`.

Other Q25 Alt mappings remain device-specific: Alt+R → `3`, Alt+H → `:`, Alt+B → `!`, Alt+I → `-`, and Alt+M → `.`. Text is committed as ordinary Unicode in logical order, allowing the target editor to handle joining and right-to-left display.
