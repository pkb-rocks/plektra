package rocks.pkb.plektra

import rocks.pkb.plektra.inputmethod.aospkeyboard.AospKeyboardView
import rocks.pkb.plektra.inputmethod.ui.KeyboardThemeColors

internal data class KeyboardThemePreset(
    val name: String,
    val background: Int,
    val divider: Int,
    val normalKey: Int,
    val specialKey: Int,
    val textAndIcons: Int,
    val ledInactive: Int,
    val ledActive: Int,
    val ledLocked: Int,
    val accent: Int,
    val cursorSwipe: Int = accent,
    val keyPopup: Int = specialKey,
    val keyPopupSelected: Int = accent,
    val suggestion: Int = normalKey,
    val statusBarButton: Int = specialKey,
    val keyCornerRadiusRatio: Float = 0.08f,
    val chromeCornerRadiusRatio: Float = 0.08f,
    val keyHeightScale: Float = 1f,
    val numberRowHeightScale: Float = 0.8f,
    val keyWidthScale: Float = 1f,
    val rowGapScale: Float = 0f,
    val distributeHorizontalSpacing: Boolean = true,
    val ortholinear: Boolean = false,
    val showLeds: Boolean = true,
    val suggestionsHeightScale: Float = 1f,
    val variationsHeightScale: Float = 1f,
    val keepsSoftwareGeometry: Boolean = false,
    val keyPopupStyle: String = SettingsManager.KEYBOARD_THEME_POPUP_STYLE_FLOATING,
    val keyPopupAttached: Boolean = true,
    val keyPopupTailEnabled: Boolean = true,
    val keyPreviewAfterLongPress: Boolean = false,
    val keyAlternatesPopupEnabled: Boolean = true,
    val textures: Map<String, KeyboardThemeTexture> = emptyMap(),
    val ledGlow: Boolean = false,
    /** Localized label for built-in presets whose [name] is only a stable identifier. */
    val labelRes: Int? = null
)

/**
 * Stable identifier of the graphite preset with orange accent and glowing light guides. Its
 * visible label is localized; themes are stored as colours, so the former name needs no alias.
 */
internal const val GRAPHITE_KEYBOARD_THEME_NAME = "Graphite"

internal fun graphiteKeyboardThemePreset(): KeyboardThemePreset =
    keyboardThemePresets().single { it.name == GRAPHITE_KEYBOARD_THEME_NAME }

internal const val EPAPER_KEYBOARD_THEME_NAME = "ePaper"

internal fun ePaperKeyboardThemePreset(): KeyboardThemePreset =
    keyboardThemePresets().single { it.name == EPAPER_KEYBOARD_THEME_NAME }

internal data class KeyboardThemeOption(
    val key: String,
    val preset: KeyboardThemePreset,
    val resetPreset: KeyboardThemePreset,
    val userSaved: Boolean = false
)

internal const val SOFTWARE_THEME_DEFAULT_KEY_CORNER_RADIUS = 0.19f
internal const val SOFTWARE_THEME_DEFAULT_CHROME_CORNER_RADIUS = 0.20f
// Compact rows, as in the Tap themes; replaced 1.5489256f (see SettingsManager.migrateCompactSoftwareKeyHeightOnce).
internal const val SOFTWARE_THEME_DEFAULT_KEY_HEIGHT = 1.2588017f
internal const val LEGACY_SOFTWARE_THEME_DEFAULT_KEY_HEIGHT = 1.5489256f
internal const val SOFTWARE_THEME_DEFAULT_NUMBER_ROW_HEIGHT = 0.8f
internal const val SOFTWARE_THEME_DEFAULT_ROW_GAP = 0.47933885f
internal const val SOFTWARE_THEME_DEFAULT_SUGGESTIONS_HEIGHT = 0.8982954f
internal const val SOFTWARE_THEME_DEFAULT_VARIATIONS_HEIGHT = 0.95914257f

internal fun KeyboardThemePreset.withSoftwareKeyboardDefaults(): KeyboardThemePreset =
    if (keepsSoftwareGeometry) {
        this
    } else {
        copy(
            keyCornerRadiusRatio = SOFTWARE_THEME_DEFAULT_KEY_CORNER_RADIUS,
            chromeCornerRadiusRatio = SOFTWARE_THEME_DEFAULT_CHROME_CORNER_RADIUS,
            keyHeightScale = SOFTWARE_THEME_DEFAULT_KEY_HEIGHT,
            numberRowHeightScale = SOFTWARE_THEME_DEFAULT_NUMBER_ROW_HEIGHT,
            rowGapScale = SOFTWARE_THEME_DEFAULT_ROW_GAP,
            ortholinear = true,
            showLeds = false,
            suggestionsHeightScale = SOFTWARE_THEME_DEFAULT_SUGGESTIONS_HEIGHT,
            variationsHeightScale = SOFTWARE_THEME_DEFAULT_VARIATIONS_HEIGHT
        )
    }

internal fun KeyboardThemePreset.toAospThemeOverride(): AospKeyboardView.ThemeOverride =
    textures.renderable().let { shown ->
        AospKeyboardView.ThemeOverride(
            background = background,
            divider = divider,
            normalKey = shown.surfaceColour(normalKey),
            specialKey = shown.surfaceColour(specialKey),
            textAndIcons = textAndIcons,
            ledInactive = ledInactive,
            ledActive = ledActive,
            ledLocked = ledLocked,
            accent = accent,
            keyPopup = keyPopup,
            keyPopupSelected = keyPopupSelected,
            keyCornerRadiusRatio = keyCornerRadiusRatio,
            keyHeightScale = keyHeightScale,
            numberRowHeightScale = numberRowHeightScale,
            keyWidthScale = keyWidthScale,
            rowGapScale = rowGapScale,
            distributeHorizontalSpacing = distributeHorizontalSpacing,
            ortholinear = ortholinear,
            keyPopupStyle = keyPopupStyle,
            keyPopupAttached = keyPopupAttached,
            keyPopupTailEnabled = keyPopupTailEnabled,
            keyPreviewAfterLongPress = keyPreviewAfterLongPress,
            keyAlternatesPopupEnabled = keyAlternatesPopupEnabled,
            textures = shown
        )
    }

internal fun KeyboardThemePreset.toKeyboardThemeColors(): KeyboardThemeColors =
    textures.renderable().let { shown ->
        KeyboardThemeColors(
            background = background,
            divider = divider,
            normalKey = shown.surfaceColour(normalKey),
            specialKey = shown.surfaceColour(specialKey),
            textAndIcons = textAndIcons,
            ledInactive = ledInactive,
            ledActive = ledActive,
            ledLocked = ledLocked,
            accent = accent,
            cursorSwipe = cursorSwipe,
            keyPopup = keyPopup,
            keyPopupSelected = keyPopupSelected,
            suggestion = shown.surfaceColour(suggestion),
            statusBarButton = shown.surfaceColour(statusBarButton),
            keyCornerRadiusRatio = keyCornerRadiusRatio,
            chromeCornerRadiusRatio = chromeCornerRadiusRatio,
            suggestionsHeightScale = suggestionsHeightScale,
            variationsHeightScale = variationsHeightScale,
            textures = shown,
            ledGlow = ledGlow
        )
    }

internal fun KeyboardThemePreset.toSettingsTheme(): SettingsManager.KeyboardThemeSettings =
    SettingsManager.KeyboardThemeSettings(
        background = background,
        divider = divider,
        normalKey = normalKey,
        specialKey = specialKey,
        textAndIcons = textAndIcons,
        ledInactive = ledInactive,
        ledActive = ledActive,
        ledLocked = ledLocked,
        accent = accent,
        cursorSwipe = cursorSwipe,
        keyPopup = keyPopup,
        keyPopupSelected = keyPopupSelected,
        suggestion = suggestion,
        statusBarButton = statusBarButton,
        keyCornerRadiusRatio = keyCornerRadiusRatio,
        chromeCornerRadiusRatio = chromeCornerRadiusRatio,
        keyHeightScale = keyHeightScale,
        numberRowHeightScale = numberRowHeightScale,
        keyWidthScale = keyWidthScale,
        rowGapScale = rowGapScale,
        distributeHorizontalSpacing = distributeHorizontalSpacing,
        ortholinear = ortholinear,
        showLeds = showLeds,
        suggestionsHeightScale = suggestionsHeightScale,
        variationsHeightScale = variationsHeightScale,
        keyPopupStyle = keyPopupStyle,
        keyPopupAttached = keyPopupAttached,
        keyPopupTailEnabled = keyPopupTailEnabled,
        keyPreviewAfterLongPress = keyPreviewAfterLongPress,
        keyAlternatesPopupEnabled = keyAlternatesPopupEnabled,
        textures = textures,
        ledGlow = ledGlow
    )

internal fun SettingsManager.KeyboardThemeSettings.toKeyboardThemePreset(name: String): KeyboardThemePreset =
    KeyboardThemePreset(
        name = name,
        background = background,
        divider = divider,
        normalKey = normalKey,
        specialKey = specialKey,
        textAndIcons = textAndIcons,
        ledInactive = ledInactive,
        ledActive = ledActive,
        ledLocked = ledLocked,
        accent = accent,
        cursorSwipe = cursorSwipe,
        keyPopup = keyPopup,
        keyPopupSelected = keyPopupSelected,
        suggestion = suggestion,
        statusBarButton = statusBarButton,
        keyCornerRadiusRatio = keyCornerRadiusRatio,
        chromeCornerRadiusRatio = chromeCornerRadiusRatio,
        keyHeightScale = keyHeightScale,
        numberRowHeightScale = numberRowHeightScale,
        keyWidthScale = keyWidthScale,
        rowGapScale = rowGapScale,
        distributeHorizontalSpacing = distributeHorizontalSpacing,
        ortholinear = ortholinear,
        showLeds = showLeds,
        suggestionsHeightScale = suggestionsHeightScale,
        variationsHeightScale = variationsHeightScale,
        keyPopupStyle = keyPopupStyle,
        keyPopupAttached = keyPopupAttached,
        keyPopupTailEnabled = keyPopupTailEnabled,
        keyPreviewAfterLongPress = keyPreviewAfterLongPress,
        keyAlternatesPopupEnabled = keyAlternatesPopupEnabled,
        textures = textures,
        ledGlow = ledGlow
    )

internal fun SettingsManager.NamedKeyboardTheme.toKeyboardThemeOption(): KeyboardThemeOption {
    val preset = theme.toKeyboardThemePreset(name)
    return KeyboardThemeOption(
        key = "saved:$name",
        preset = preset,
        resetPreset = preset,
        userSaved = true
    )
}

internal fun keyboardThemeSwatches(): List<Int> = keyboardThemePresets()
    .flatMap { preset ->
        listOf(
            preset.background,
            preset.divider,
            preset.normalKey,
            preset.specialKey,
            preset.textAndIcons,
            preset.ledInactive,
            preset.ledActive,
            preset.ledLocked,
            preset.cursorSwipe,
            preset.keyPopup,
            preset.keyPopupSelected,
            preset.suggestion,
            preset.statusBarButton
        )
    }
    // The RGB editor cannot represent the transparent backgrounds of full presets.
    .filter { it ushr 24 == 0xFF }
    .distinct()

internal fun keyboardThemePresets(): List<KeyboardThemePreset> = (listOf(
    KeyboardThemePreset("Plektra Dark", 0xFF000000.toInt(), 0xFF2C3136.toInt(), 0xFF15191D.toInt(), 0xFF2B3138.toInt(), 0xFFEFEFEF.toInt(), 0xFF303030.toInt(), 0xFF6496FF.toInt(), 0xFFF76300.toInt(), 0xFF6496FF.toInt(), keyCornerRadiusRatio = 0.10f, chromeCornerRadiusRatio = 0.10f),
    KeyboardThemePreset("Plektra Light", 0xFFF8FAFC.toInt(), 0xFFC7CDD4.toInt(), 0xFFFFFFFF.toInt(), 0xFFE0E6EE.toInt(), 0xFF171A1F.toInt(), 0xFFD1D5DB.toInt(), 0xFF276EF1.toInt(), 0xFFD65A00.toInt(), 0xFF276EF1.toInt(), keyCornerRadiusRatio = 0.10f, chromeCornerRadiusRatio = 0.10f),
    KeyboardThemePreset(
        name = "Coral", background = 0xFFFFF4E8.toInt(), divider = 0xFFD78B75.toInt(),
        normalKey = 0xFFFFCCBC.toInt(), specialKey = 0xFFFBAB87.toInt(),
        textAndIcons = 0xFF40221A.toInt(), ledInactive = 0xFF9B6857.toInt(),
        ledActive = 0xFF008AA0.toInt(), ledLocked = 0xFFBA1D58.toInt(), accent = 0xFFE24D20.toInt(),
        suggestion = 0xFFFFDEC6.toInt(), keyPopup = 0xFFFFDEC6.toInt(), keyPopupSelected = 0xFFFBAB87.toInt(),
        keyCornerRadiusRatio = 0.10f, chromeCornerRadiusRatio = 0.10f
    ),
    KeyboardThemePreset(
        name = "Cobalt", background = 0xFF072D58.toInt(), divider = 0xFF2196E1.toInt(),
        normalKey = 0xFF075CAE.toInt(), specialKey = 0xFF034779.toInt(),
        textAndIcons = 0xFFFFFFFF.toInt(), ledInactive = 0xFF64A1C5.toInt(),
        ledActive = 0xFFFCEA10.toInt(), ledLocked = 0xFFFF7E55.toInt(), accent = 0xFF02BCD4.toInt(),
        suggestion = 0xFF034779.toInt(), keyPopup = 0xFF034779.toInt(), keyPopupSelected = 0xFF075CAE.toInt(),
        keyCornerRadiusRatio = 0.10f, chromeCornerRadiusRatio = 0.10f
    ),
    KeyboardThemePreset("Cloud Tap", 0xFFE1E3E7.toInt(), 0xFFD4D7DD.toInt(), 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt(), 0xFF050505.toInt(), 0xFFC2C6CE.toInt(), 0xFF0A84FF.toInt(), 0xFFFF9500.toInt(), 0xFF0A84FF.toInt(), 0xFF0A84FF.toInt(), 0xFFFFFFFF.toInt(), 0xFF0A84FF.toInt(), 0xFFDDE0E5.toInt(), 0xFFFFFFFF.toInt(), 0.18186983f, 0.35f, 1.2588017f, 0.971126f, 0.94148767f, 1.05f, true, true, false, 0.9f, 0.88f, true),
    KeyboardThemePreset("Moon Tap", 0xFF111111.toInt(), 0xFF303030.toInt(), 0xFF3A3A3C.toInt(), 0xFF3A3A3C.toInt(), 0xFFF8F8F8.toInt(), 0xFF303030.toInt(), 0xFF409CFF.toInt(), 0xFFFF9F0A.toInt(), 0xFF409CFF.toInt(), 0xFF409CFF.toInt(), 0xFF3A3A3C.toInt(), 0xFF409CFF.toInt(), 0xFF171717.toInt(), 0xFF1C1C1E.toInt(), 0.18186983f, 0.35f, 1.2588017f, 0.971126f, 0.94148767f, 1.05f, true, true, false, 0.9f, 0.88f, true),
    KeyboardThemePreset("Classic Cloud", 0xFFCCD2DC.toInt(), 0xFF9EA5AF.toInt(), 0xFFFFFFFF.toInt(), 0xFFAFB6C2.toInt(), 0xFF000000.toInt(), 0xFFAEB5C0.toInt(), 0xFF007AFF.toInt(), 0xFFFF9500.toInt(), 0xFF007AFF.toInt(), 0xFF007AFF.toInt(), 0xFFFFFFFF.toInt(), 0xFF007AFF.toInt(), 0xFFCCD2DC.toInt(), 0xFFAFB6C2.toInt(), 0.118f, 0.09f, 1.2588017f, 0.971126f, 0.94148767f, 1.05f, true, false, false, 0.9f, 0.88f, true, SettingsManager.KEYBOARD_THEME_POPUP_STYLE_CLASSIC),
    KeyboardThemePreset("Classic Midnight", 0xFF1C1C1E.toInt(), 0xFF4A4A4D.toInt(), 0xFF3A3A3C.toInt(), 0xFF2C2C2E.toInt(), 0xFFFFFFFF.toInt(), 0xFF404044.toInt(), 0xFF0A84FF.toInt(), 0xFFFF9F0A.toInt(), 0xFF0A84FF.toInt(), 0xFF0A84FF.toInt(), 0xFF3A3A3C.toInt(), 0xFF0A84FF.toInt(), 0xFF202124.toInt(), 0xFF2C2C2E.toInt(), 0.118f, 0.09f, 1.2588017f, 0.971126f, 0.94148767f, 1.05f, true, false, false, 0.9f, 0.88f, true, SettingsManager.KEYBOARD_THEME_POPUP_STYLE_CLASSIC),
    KeyboardThemePreset(EPAPER_KEYBOARD_THEME_NAME, 0xFFF2F2F2.toInt(), 0xFF9E9E9E.toInt(), 0xFFFAFAFA.toInt(), 0xFFDDDDDD.toInt(), 0xFF111111.toInt(), 0xFFB0B0B0.toInt(), 0xFF555555.toInt(), 0xFF111111.toInt(), 0xFF3F8C96.toInt()),
    KeyboardThemePreset("High Contrast", 0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFF0D0D0D.toInt(), 0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFF555555.toInt(), 0xFF00E5FF.toInt(), 0xFFFFEA00.toInt(), 0xFFFFEA00.toInt()),
    KeyboardThemePreset("Warm", 0xFF241F1A.toInt(), 0xFF6F6255.toInt(), 0xFF352E27.toInt(), 0xFF5B4734.toInt(), 0xFFFFF1DD.toInt(), 0xFF665A4E.toInt(), 0xFFE0B05D.toInt(), 0xFFE06A4B.toInt(), 0xFFE0B05D.toInt()),
    KeyboardThemePreset("Solarized Dark", 0xFF002B36.toInt(), 0xFF586E75.toInt(), 0xFF073642.toInt(), 0xFF16424D.toInt(), 0xFFEEE8D5.toInt(), 0xFF586E75.toInt(), 0xFF2AA198.toInt(), 0xFFB58900.toInt(), 0xFF2AA198.toInt()),
    KeyboardThemePreset("Solarized Light", 0xFFFDF6E3.toInt(), 0xFF93A1A1.toInt(), 0xFFFFFBEC.toInt(), 0xFFEEE8D5.toInt(), 0xFF073642.toInt(), 0xFFB8B7AA.toInt(), 0xFF268BD2.toInt(), 0xFFCB4B16.toInt(), 0xFF268BD2.toInt()),
    KeyboardThemePreset("Monokai", 0xFF272822.toInt(), 0xFF75715E.toInt(), 0xFF3E3D32.toInt(), 0xFF49483E.toInt(), 0xFFF8F8F2.toInt(), 0xFF75715E.toInt(), 0xFFA6E22E.toInt(), 0xFFFFD866.toInt(), 0xFF66D9EF.toInt()),
    KeyboardThemePreset("Dracula", 0xFF282A36.toInt(), 0xFF6272A4.toInt(), 0xFF343746.toInt(), 0xFF44475A.toInt(), 0xFFF8F8F2.toInt(), 0xFF6272A4.toInt(), 0xFFFF79C6.toInt(), 0xFFF1FA8C.toInt(), 0xFFBD93F9.toInt()),
    KeyboardThemePreset("Nord", 0xFF2E3440.toInt(), 0xFF4C566A.toInt(), 0xFF3B4252.toInt(), 0xFF434C5E.toInt(), 0xFFECEFF4.toInt(), 0xFF4C566A.toInt(), 0xFF88C0D0.toInt(), 0xFFEBCB8B.toInt(), 0xFF88C0D0.toInt()),
    KeyboardThemePreset(
        name = GRAPHITE_KEYBOARD_THEME_NAME, background = 0xFF1F1E1D.toInt(), divider = 0xFF2B2A29.toInt(),
        normalKey = 0xFF3B3A39.toInt(), specialKey = 0xFF575553.toInt(),
        textAndIcons = 0xFFEDEAE6.toInt(), ledInactive = 0xFF34312F.toInt(),
        ledActive = 0xFFE22A20.toInt(), ledLocked = 0xFFFFA43C.toInt(), accent = 0xFFE66C26.toInt(),
        suggestion = 0xFF1F1E1D.toInt(), keyPopup = 0xFF4A4846.toInt(), keyPopupSelected = 0xFFE66C26.toInt(),
        keyCornerRadiusRatio = 0.22f, chromeCornerRadiusRatio = 0.24f, ledGlow = true,
        labelRes = R.string.keyboard_theme_graphite
    ),
    KeyboardThemePreset("Volcanic Dusk", 0xFF1B141A.toInt(), 0xFF5D3B4F.toInt(), 0xFF2A2028.toInt(), 0xFF723650.toInt(), 0xFFFFEDF5.toInt(), 0xFF66515F.toInt(), 0xFFFF5D9E.toInt(), 0xFFFFB000.toInt(), 0xFFFF5D9E.toInt())
) + modernKeyboardThemeFamilies()).flatMap { preset ->
    when (preset.name) {
        "Plektra Dark", "Plektra Light" -> listOf(
            preset,
            preset.copy(
                name = preset.name.replace("Plektra", "Transparent"),
                background = preset.background and 0x00FFFFFF,
                keyCornerRadiusRatio = 0.10f,
                chromeCornerRadiusRatio = 0.35f
            )
        )
        else -> listOf(preset)
    }
}

/**
 * Four modern families, each as a light and a dark preset. They are offered
 * next to the existing presets and never selected automatically.
 * Slate: neutral and flat. Meadow: soft tonal green with round keys.
 * Ink: monochrome with one warm accent and tight corners. Dusk: tonal violet.
 */
internal fun modernKeyboardThemeFamilies(): List<KeyboardThemePreset> = listOf(
    KeyboardThemePreset(
        name = "Slate Light", background = 0xFFEEF1F4.toInt(), divider = 0xFFC9D0D8.toInt(),
        normalKey = 0xFFFFFFFF.toInt(), specialKey = 0xFFDCE2E8.toInt(), textAndIcons = 0xFF1B1F24.toInt(),
        ledInactive = 0xFFC3CAD2.toInt(), ledActive = 0xFF00796B.toInt(), ledLocked = 0xFFC2410C.toInt(),
        accent = 0xFF00796B.toInt(), keyPopup = 0xFFFFFFFF.toInt(), keyPopupSelected = 0xFF00796B.toInt(),
        suggestion = 0xFFF6F8FA.toInt(), statusBarButton = 0xFFDCE2E8.toInt(),
        keyCornerRadiusRatio = 0.14f, chromeCornerRadiusRatio = 0.14f
    ),
    KeyboardThemePreset(
        name = "Slate Dark", background = 0xFF121417.toInt(), divider = 0xFF3A4048.toInt(),
        normalKey = 0xFF23272C.toInt(), specialKey = 0xFF31363C.toInt(), textAndIcons = 0xFFE8EAED.toInt(),
        ledInactive = 0xFF3A4048.toInt(), ledActive = 0xFF4DB6AC.toInt(), ledLocked = 0xFFFB923C.toInt(),
        accent = 0xFF4DB6AC.toInt(), keyPopup = 0xFF31363C.toInt(), keyPopupSelected = 0xFF2E7D74.toInt(),
        suggestion = 0xFF1A1D21.toInt(), statusBarButton = 0xFF31363C.toInt(),
        keyCornerRadiusRatio = 0.14f, chromeCornerRadiusRatio = 0.14f
    ),
    KeyboardThemePreset(
        name = "Meadow Light", background = 0xFFEEF3EA.toInt(), divider = 0xFFC3D3BC.toInt(),
        normalKey = 0xFFFBFDF7.toInt(), specialKey = 0xFFD6E5CF.toInt(), textAndIcons = 0xFF1A2318.toInt(),
        ledInactive = 0xFFBFCDB8.toInt(), ledActive = 0xFF3A6A35.toInt(), ledLocked = 0xFFB4542A.toInt(),
        accent = 0xFF3A6A35.toInt(), keyPopup = 0xFFFBFDF7.toInt(), keyPopupSelected = 0xFF3A6A35.toInt(),
        suggestion = 0xFFF4F8F0.toInt(), statusBarButton = 0xFFD6E5CF.toInt(),
        keyCornerRadiusRatio = 0.22f, chromeCornerRadiusRatio = 0.24f
    ),
    KeyboardThemePreset(
        name = "Meadow Dark", background = 0xFF111710.toInt(), divider = 0xFF35432F.toInt(),
        normalKey = 0xFF1E271C.toInt(), specialKey = 0xFF2D3B2A.toInt(), textAndIcons = 0xFFE2EBDC.toInt(),
        ledInactive = 0xFF35432F.toInt(), ledActive = 0xFF9DD58F.toInt(), ledLocked = 0xFFF2A36B.toInt(),
        accent = 0xFF9DD58F.toInt(), keyPopup = 0xFF2D3B2A.toInt(), keyPopupSelected = 0xFF4E7A45.toInt(),
        suggestion = 0xFF171F15.toInt(), statusBarButton = 0xFF2D3B2A.toInt(),
        keyCornerRadiusRatio = 0.22f, chromeCornerRadiusRatio = 0.24f
    ),
    KeyboardThemePreset(
        name = "Ink Light", background = 0xFFFAFAF7.toInt(), divider = 0xFFD4D3CE.toInt(),
        normalKey = 0xFFFFFFFF.toInt(), specialKey = 0xFFE7E6E1.toInt(), textAndIcons = 0xFF111111.toInt(),
        ledInactive = 0xFFCFCEC8.toInt(), ledActive = 0xFF111111.toInt(), ledLocked = 0xFFE4572E.toInt(),
        accent = 0xFFE4572E.toInt(), keyPopup = 0xFFFFFFFF.toInt(), keyPopupSelected = 0xFFE4572E.toInt(),
        suggestion = 0xFFF3F2EE.toInt(), statusBarButton = 0xFFE7E6E1.toInt(),
        keyCornerRadiusRatio = 0.06f, chromeCornerRadiusRatio = 0.06f
    ),
    KeyboardThemePreset(
        name = "Ink Dark", background = 0xFF0A0A0A.toInt(), divider = 0xFF333333.toInt(),
        normalKey = 0xFF1A1A1A.toInt(), specialKey = 0xFF262626.toInt(), textAndIcons = 0xFFF5F5F5.toInt(),
        ledInactive = 0xFF333333.toInt(), ledActive = 0xFFF5F5F5.toInt(), ledLocked = 0xFFFF7043.toInt(),
        accent = 0xFFFF7043.toInt(), keyPopup = 0xFF262626.toInt(), keyPopupSelected = 0xFFB4482A.toInt(),
        suggestion = 0xFF121212.toInt(), statusBarButton = 0xFF262626.toInt(),
        keyCornerRadiusRatio = 0.06f, chromeCornerRadiusRatio = 0.06f
    ),
    KeyboardThemePreset(
        name = "Dusk Light", background = 0xFFF1EFF8.toInt(), divider = 0xFFCDC7E2.toInt(),
        normalKey = 0xFFFFFFFF.toInt(), specialKey = 0xFFDFDAF0.toInt(), textAndIcons = 0xFF1D1A29.toInt(),
        ledInactive = 0xFFC8C2DD.toInt(), ledActive = 0xFF5B4BC4.toInt(), ledLocked = 0xFFC2410C.toInt(),
        accent = 0xFF5B4BC4.toInt(), keyPopup = 0xFFFFFFFF.toInt(), keyPopupSelected = 0xFF5B4BC4.toInt(),
        suggestion = 0xFFF7F5FC.toInt(), statusBarButton = 0xFFDFDAF0.toInt(),
        keyCornerRadiusRatio = 0.18f, chromeCornerRadiusRatio = 0.20f
    ),
    KeyboardThemePreset(
        name = "Dusk Dark", background = 0xFF15131D.toInt(), divider = 0xFF3D3754.toInt(),
        normalKey = 0xFF242031.toInt(), specialKey = 0xFF332D46.toInt(), textAndIcons = 0xFFECE8F7.toInt(),
        ledInactive = 0xFF3D3754.toInt(), ledActive = 0xFFB3A6FF.toInt(), ledLocked = 0xFFFDBA74.toInt(),
        accent = 0xFFB3A6FF.toInt(), keyPopup = 0xFF332D46.toInt(), keyPopupSelected = 0xFF5B4BC4.toInt(),
        suggestion = 0xFF1B1825.toInt(), statusBarButton = 0xFF332D46.toInt(),
        keyCornerRadiusRatio = 0.18f, chromeCornerRadiusRatio = 0.20f
    )
)
