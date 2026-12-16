package rocks.pkb.plektra.settings

import rocks.pkb.plektra.SettingLinkIds
import rocks.pkb.plektra.backup.PreferenceValueType

/**
 * Central registry of declarative [SettingSpec] definitions and curated
 * [CapabilityRecipe] combinations. Bridges directly to BackupContract,
 * DirectBootKeyboardConfig, SettingLinks, and the Settings API.
 */
class SettingsRegistry(
    specs: List<SettingSpec<*>>,
    recipes: List<CapabilityRecipe>
) {
    private val byId: Map<String, SettingSpec<*>> = specs.associateBy { it.id }
    private val byStorageKey: Map<String, SettingSpec<*>> = specs.associateBy { it.storageKey }
    private val orderedSpecs: List<SettingSpec<*>> = specs.toList()
    private val orderedRecipes: List<CapabilityRecipe> = recipes.toList()

    init {
        require(byId.size == specs.size) { "Duplicate setting spec IDs detected" }
        require(byStorageKey.size == specs.size) { "Duplicate storage keys detected" }
    }

    fun allSpecs(): List<SettingSpec<*>> = orderedSpecs
    fun allRecipes(): List<CapabilityRecipe> = orderedRecipes
    fun byDomain(domain: SettingDomain): List<SettingSpec<*>> = orderedSpecs.filter { it.domain == domain }

    fun findByIdOrKey(idOrKey: String): SettingSpec<*>? = byId[idOrKey] ?: byStorageKey[idOrKey]

    /** Generates BackupContract-compatible preference type map for all included specs. */
    fun backupPreferenceTypes(): Map<String, PreferenceValueType> =
        orderedSpecs
            .filter { it.backupPolicy != BackupPolicy.EXCLUDE }
            .associate { it.storageKey to it.codec.valueType }

    /** Generates DirectBootKeyboardConfig-compatible allowlist for mirrored specs. */
    fun directBootKeys(): Set<String> =
        orderedSpecs
            .filter { it.directBootPolicy == DirectBootPolicy.MIRROR }
            .map { it.storageKey }
            .toSet()

    /** Returns specs partitioned by SyncScope for multi-device sync (#143). */
    fun specsBySyncScope(scope: SyncScope): List<SettingSpec<*>> =
        orderedSpecs.filter { it.syncScope == scope }
}

/**
 * First vertical slice of declarative domain schemas:
 * - [Modifiers]: modifier latching, Alt/SYM binding, Nav Mode, forward-delete.
 * - [BarAppearance]: hardware-only mode, slim mode, caption bar, shared-row priority, LEDs, caret badge.
 * - [TypingAndSuggestions]: core smart typing and suggestions toggles with real effectiveness rules (#198).
 */
object PlektraSettingsCatalog {

    // --- Domain: MODIFIERS ---
    val clearAltOnSpace = SettingSpec(
        id = "modifiers.clear_alt_on_space",
        storageKey = "clear_alt_on_space",
        domain = SettingDomain.MODIFIERS,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { true },
        title = "Clear Alt on Space",
        summary = "Automatically clears a one-shot Alt modifier when pressing Space.",
        deepLinkId = SettingLinkIds.TEXT_INPUT_CLEAR_ALT_ON_SPACE,
        searchKeywords = listOf("alt", "space", "modifier", "clear", "latch"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val altModifierBinding = SettingSpec(
        id = "modifiers.alt_binding",
        storageKey = "alt_modifier_binding",
        domain = SettingDomain.MODIFIERS,
        codec = SettingCodec.StringCodec,
        defaultResolver = { "device_sym:auto" },
        validator = { value ->
            val fixed = setOf("device_sym:auto", "sym:first_enabled", "sym:emoji", "sym:symbols")
            val isDeviceProfile = value.startsWith("device_sym:") && value.removePrefix("device_sym:").isNotBlank()
            if (value in fixed || isDeviceProfile) ValidationResult.Valid
            else ValidationResult.Invalid(
                "Expected one of $fixed or 'device_sym:<profileId>', got '$value'"
            )
        },
        title = "Alt key layer binding",
        summary = "Selects which character layer the physical Alt key activates.",
        deepLinkId = SettingLinkIds.MODIFIERS_ALT_BINDING,
        searchKeywords = listOf("alt", "sym", "layer", "symbols", "emoji"),
        syncScope = SyncScope.DEVICE_OVERRIDE,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val symAutoClose = SettingSpec(
        id = "modifiers.sym_auto_close",
        storageKey = "sym_auto_close",
        domain = SettingDomain.MODIFIERS,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { true },
        title = "Auto-close SYM layer",
        summary = "Closes the SYM symbol layer automatically after inserting a character.",
        deepLinkId = SettingLinkIds.SYM_AUTO_CLOSE,
        searchKeywords = listOf("sym", "close", "symbols", "layer"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val navModeEnabled = SettingSpec(
        id = "modifiers.nav_mode_enabled",
        storageKey = "nav_mode_enabled",
        domain = SettingDomain.MODIFIERS,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { true },
        title = "Navigation Mode",
        summary = "Allows double-tapping Ctrl to latch Navigation Mode for cursor and shortcut keys.",
        deepLinkId = SettingLinkIds.NAV_MODE_ENABLED,
        searchKeywords = listOf("nav", "navigation", "ctrl", "cursor", "arrows", "latch"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val navModeCtrlHoldEnabled = SettingSpec(
        id = "modifiers.nav_mode_ctrl_hold",
        storageKey = "nav_mode_ctrl_hold_enabled",
        domain = SettingDomain.MODIFIERS,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { false },
        title = "Hold Ctrl for Navigation",
        summary = "Enables navigation shortcuts while holding the physical Ctrl key.",
        deepLinkId = SettingLinkIds.NAV_MODE_CTRL_HOLD,
        searchKeywords = listOf("nav", "ctrl", "hold", "shortcuts"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val layoutAwareCtrlShortcuts = SettingSpec(
        id = "modifiers.layout_aware_ctrl_shortcuts",
        storageKey = "layout_aware_ctrl_shortcuts",
        domain = SettingDomain.MODIFIERS,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { false },
        title = "Layout-aware Ctrl shortcuts",
        summary = "Maps Ctrl+C/V/X/A/Z according to the active keyboard layout (e.g. QWERTZ Y/Z).",
        deepLinkId = SettingLinkIds.NAV_MODE_LAYOUT_AWARE_CTRL_SHORTCUTS,
        searchKeywords = listOf("ctrl", "shortcuts", "qwertz", "azerty", "layout"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val shiftBackspaceDelete = SettingSpec(
        id = "modifiers.shift_backspace_delete",
        storageKey = "shift_backspace_delete",
        domain = SettingDomain.MODIFIERS,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { false },
        title = "Shift + Backspace forward delete",
        summary = "Deletes the character in front of the cursor when pressing Shift + Backspace.",
        deepLinkId = SettingLinkIds.TEXT_INPUT_SHIFT_BACKSPACE_DELETE,
        searchKeywords = listOf("shift", "backspace", "delete", "forward"),
        syncScope = SyncScope.DEVICE_OVERRIDE,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val altBackspaceDelete = SettingSpec(
        id = "modifiers.alt_backspace_delete",
        storageKey = "alt_backspace_delete",
        domain = SettingDomain.MODIFIERS,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { false },
        title = "Alt + Backspace forward delete",
        summary = "Deletes the character in front of the cursor when pressing Alt + Backspace.",
        deepLinkId = SettingLinkIds.TEXT_INPUT_ALT_BACKSPACE_DELETE,
        searchKeywords = listOf("alt", "backspace", "delete", "forward"),
        syncScope = SyncScope.DEVICE_OVERRIDE,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    // --- Domain: BAR_APPEARANCE ---
    val hardwareOnlyMode = SettingSpec(
        id = "bar.hardware_only_mode",
        storageKey = "hardware_only_mode",
        domain = SettingDomain.BAR_APPEARANCE,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { false },
        title = "Hardware-only mode",
        summary = "Hides all Plektra on-screen surfaces (keyboard bar, panels, and touch keyboard) for pure hardware typing.",
        deepLinkId = SettingLinkIds.KEYBOARD_BAR_HARDWARE_ONLY,
        searchKeywords = listOf("hardware", "hide", "minimal", "bar", "surface", "invisible"),
        syncScope = SyncScope.DEVICE_OVERRIDE,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR,
        sideEffects = listOf("Hides keyboard bar, suggestions strip, and on-screen keyboard while active")
    )

    val hideImeCaptionBar = SettingSpec(
        id = "bar.hide_ime_caption_bar",
        storageKey = "hide_ime_caption_bar",
        domain = SettingDomain.BAR_APPEARANCE,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { false },
        title = "Hide Android IME caption bar",
        summary = "Requests hiding Android's bottom keyboard-switcher/back strip under Plektra.",
        deepLinkId = SettingLinkIds.KEYBOARD_BAR_HIDE_IME_CAPTION,
        searchKeywords = listOf("caption", "navigation", "bottom", "strip", "hide"),
        syncScope = SyncScope.DEVICE_OVERRIDE,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.EXCLUDE
    )

    val sharedRowVariationsFirst = SettingSpec(
        id = "bar.shared_row_variations_first",
        storageKey = "shared_row_variations_first",
        domain = SettingDomain.BAR_APPEARANCE,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { false },
        title = "Variations before suggestions in shared row",
        summary = "Gives character variations priority over word suggestions when both share one toolbar row.",
        deepLinkId = SettingLinkIds.KEYBOARD_BAR_SHARED_ROW_VARIATIONS_FIRST,
        searchKeywords = listOf("variations", "suggestions", "shared", "row", "priority"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR,
        effectivenessResolver = { stored, ctx ->
            if (ctx.isHardwareOnlyMode) {
                EffectiveResolution(
                    settingId = "bar.shared_row_variations_first",
                    storedValue = stored,
                    effectiveValue = false,
                    isEffective = false,
                    reason = "Inactive while hardware-only mode hides the keyboard bar"
                )
            } else {
                EffectiveResolution("bar.shared_row_variations_first", stored, stored, true)
            }
        }
    )

    val slimModeOverride = SettingSpec(
        id = "bar.slim_mode_override",
        storageKey = "slim_mode_override",
        domain = SettingDomain.BAR_APPEARANCE,
        codec = SettingCodec.StringCodec,
        defaultResolver = { "full_status_bar" },
        allowedValues = setOf("slim", "full_status_bar"),
        title = "Slim bar profile",
        summary = "Chooses between full status bar and compact Slim keyboard bar density.",
        searchKeywords = listOf("slim", "compact", "normal", "bar", "height"),
        syncScope = SyncScope.DEVICE_OVERRIDE,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val modifierIndicatorMode = SettingSpec(
        id = "bar.modifier_indicator_mode",
        storageKey = "modifier_indicator_mode",
        domain = SettingDomain.BAR_APPEARANCE,
        codec = SettingCodec.StringCodec,
        defaultResolver = { "bottom_strip" },
        validator = { value ->
            val singleLegacy = setOf("off", "bottom", "bottom_and_menu", "menu")
            val validTokens = setOf("bottom_strip", "menu_bar", "status_bar")
            val tokens = value.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            if (value in singleLegacy || (tokens.isNotEmpty() && tokens.all { it in validTokens })) {
                ValidationResult.Valid
            } else {
                ValidationResult.Invalid("Invalid modifier indicator encoding '$value'")
            }
        },
        title = "Modifier indicator style",
        summary = "Controls whether active Shift/Alt/Ctrl/SYM states appear as bottom strip LEDs, menu bar, status bar, or off.",
        searchKeywords = listOf("led", "modifier", "indicator", "light", "status"),
        syncScope = SyncScope.DEVICE_OVERRIDE,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val caretModifierBadge = SettingSpec(
        id = "bar.caret_modifier_badge",
        storageKey = "caret_modifier_badge",
        domain = SettingDomain.BAR_APPEARANCE,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { false },
        title = "Floating cursor modifier badge",
        summary = "Shows active or locked modifier symbols floating right beside the text cursor.",
        searchKeywords = listOf("caret", "cursor", "badge", "floating", "modifier"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.EXCLUDE
    )

    val keyboardBarTextScale = SettingSpec(
        id = "bar.text_scale",
        storageKey = "keyboard_bar_text_scale",
        domain = SettingDomain.BAR_APPEARANCE,
        codec = SettingCodec.FloatCodec,
        defaultResolver = { 1.0f },
        validator = { v ->
            if (v in 0.75f..1.5f) ValidationResult.Valid
            else ValidationResult.Invalid("Text scale must be between 0.75 and 1.50")
        },
        title = "Keyboard bar text scale",
        summary = "Scales suggestion and variation label text size in the keyboard toolbar.",
        searchKeywords = listOf("font", "size", "scale", "text", "bar"),
        syncScope = SyncScope.DEVICE_OVERRIDE,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val eInkMode = SettingSpec(
        id = "bar.e_ink_mode",
        storageKey = "e_ink_mode",
        domain = SettingDomain.BAR_APPEARANCE,
        codec = SettingCodec.StringCodec,
        defaultResolver = { EInkMode.AUTO.storageValue },
        allowedValues = EInkMode.entries.mapTo(linkedSetOf()) { it.storageValue },
        title = "E-Ink mode",
        summary = "Uses the ePaper keyboard theme by default and disables keyboard UI animations, transitions, ripples, and decorative redraws.",
        deepLinkId = SettingLinkIds.APP_APPEARANCE_E_INK_MODE,
        searchKeywords = listOf("e-ink", "eink", "epaper", "boox", "onyx", "animations", "refresh", "display"),
        syncScope = SyncScope.DEVICE_OVERRIDE,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR,
        effectivenessResolver = { stored, ctx ->
            val mode = EInkMode.fromStorage(stored)
            val effective = if (mode.isActive(ctx.isEInkDevice)) EInkMode.ON.storageValue else EInkMode.OFF.storageValue
            val reason = when (mode) {
                EInkMode.AUTO -> if (ctx.isEInkDevice) {
                    "Active automatically on a detected E-Ink device"
                } else {
                    "Inactive automatically because no E-Ink device was detected"
                }
                EInkMode.ON, EInkMode.OFF -> null
            }
            EffectiveResolution(
                settingId = "bar.e_ink_mode",
                storedValue = stored,
                effectiveValue = effective,
                isEffective = true,
                reason = reason
            )
        }
    )

    // --- Domain: SUGGESTIONS & TYPING (key cross-cutting rules) ---
    val suggestionsEnabled = SettingSpec(
        id = "suggestions.enabled",
        storageKey = "suggestions_enabled",
        domain = SettingDomain.SUGGESTIONS,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { true },
        title = "Word suggestions",
        summary = "Displays predictive word completions in the keyboard bar as you type.",
        deepLinkId = SettingLinkIds.AUTO_CORRECTION_SUGGESTIONS,
        searchKeywords = listOf("suggestions", "predictions", "completions", "words"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.EXCLUDE,
        effectivenessResolver = { stored, ctx ->
            when {
                !stored -> EffectiveResolution("suggestions.enabled", false, false, true)
                ctx.isPasswordOrRestrictedField -> EffectiveResolution(
                    "suggestions.enabled", true, false, false,
                    "Suppressed in password or restricted text fields"
                )
                ctx.isRawModeApp -> EffectiveResolution(
                    "suggestions.enabled", true, false, false,
                    "Suppressed because the active app is configured for raw typing mode"
                )
                ctx.isHardwareOnlyMode -> EffectiveResolution(
                    "suggestions.enabled", true, false, false,
                    "Hidden while hardware-only mode is enabled"
                )
                else -> EffectiveResolution("suggestions.enabled", true, true, true)
            }
        }
    )

    val autoCorrectEnabled = SettingSpec(
        id = "suggestions.auto_correct",
        storageKey = "auto_correct_enabled",
        domain = SettingDomain.SUGGESTIONS,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { true },
        title = "Auto-correction",
        summary = "Replaces mistyped words automatically on word boundaries.",
        deepLinkId = SettingLinkIds.AUTO_CORRECTION_TEXT_REPLACEMENTS,
        searchKeywords = listOf("autocorrect", "typo", "replace", "spelling"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.EXCLUDE,
        effectivenessResolver = { stored, ctx ->
            when {
                !stored -> EffectiveResolution("suggestions.auto_correct", false, false, true)
                ctx.isPasswordOrRestrictedField -> EffectiveResolution(
                    "suggestions.auto_correct", true, false, false,
                    "Disabled in password or restricted text fields"
                )
                ctx.isRawModeApp -> EffectiveResolution(
                    "suggestions.auto_correct", true, false, false,
                    "Disabled in raw typing mode apps"
                )
                else -> EffectiveResolution("suggestions.auto_correct", true, true, true)
            }
        }
    )

    val compoundSuggestionsEnabled = SettingSpec(
        id = "suggestions.compound_suggestions",
        storageKey = "suggestions_compound_enabled",
        domain = SettingDomain.SUGGESTIONS,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { true },
        title = "Compound word suggestions",
        summary = "Splits and repairs long German compounds and subwords in the suggestion bar without silent replacement.",
        deepLinkId = SettingLinkIds.AUTO_CORRECTION_SUGGESTIONS,
        searchKeywords = listOf("compound", "komposita", "subword", "suggestions", "german"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.EXCLUDE,
        effectivenessResolver = { stored, ctx ->
            when {
                !stored -> EffectiveResolution("suggestions.compound_suggestions", false, false, true)
                ctx.isPasswordOrRestrictedField -> EffectiveResolution(
                    "suggestions.compound_suggestions", true, false, false,
                    "Suppressed in password or restricted text fields"
                )
                ctx.isRawModeApp -> EffectiveResolution(
                    "suggestions.compound_suggestions", true, false, false,
                    "Suppressed because the active app is configured for raw typing mode"
                )
                ctx.isHardwareOnlyMode -> EffectiveResolution(
                    "suggestions.compound_suggestions", true, false, false,
                    "Hidden while hardware-only mode is enabled"
                )
                else -> EffectiveResolution("suggestions.compound_suggestions", true, true, true)
            }
        }
    )

    val compoundAutocorrectEnabled = SettingSpec(
        id = "suggestions.compound_autocorrect",
        storageKey = "suggestions_compound_autocorrect_enabled",
        domain = SettingDomain.SUGGESTIONS,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = {
            rocks.pkb.plektra.BuildConfig.RELEASE_CHANNEL == "nightly" &&
                !rocks.pkb.plektra.BuildConfig.IS_FDROID_BUILD
        },
        title = "Compound auto-replace",
        summary = "Automatically replaces high-confidence typos inside German compound words while protecting novel compounds.",
        deepLinkId = SettingLinkIds.AUTO_CORRECTION_LANGUAGES,
        searchKeywords = listOf("compound", "komposita", "autocorrect", "replace", "subword"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.EXCLUDE,
        effectivenessResolver = { stored, ctx ->
            when {
                !stored -> EffectiveResolution("suggestions.compound_autocorrect", false, false, true)
                ctx.isPasswordOrRestrictedField -> EffectiveResolution(
                    "suggestions.compound_autocorrect", true, false, false,
                    "Disabled in password or restricted text fields"
                )
                ctx.isRawModeApp -> EffectiveResolution(
                    "suggestions.compound_autocorrect", true, false, false,
                    "Disabled in raw typing mode apps"
                )
                else -> EffectiveResolution("suggestions.compound_autocorrect", true, true, true)
            }
        }
    )

    val neuralLmRerankEnabled = SettingSpec(
        id = "suggestions.neural_lm_rerank",
        storageKey = "suggestions_neural_lm_rerank_enabled",
        domain = SettingDomain.SUGGESTIONS,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = {
            rocks.pkb.plektra.BuildConfig.RELEASE_CHANNEL == "nightly" &&
                !rocks.pkb.plektra.BuildConfig.IS_FDROID_BUILD
        },
        title = "On-device language models",
        summary = "Use installed language packs to rank spelling suggestions and predict the next word offline.",
        deepLinkId = SettingLinkIds.LANGUAGE_MODELS,
        searchKeywords = listOf("neural", "onnx", "lm", "rerank", "ai", "experimental"),
        syncScope = SyncScope.DEVICE_OVERRIDE,
        backupPolicy = BackupPolicy.EXCLUDE,
        directBootPolicy = DirectBootPolicy.EXCLUDE,
        effectivenessResolver = { stored, ctx ->
            when {
                !stored -> EffectiveResolution("suggestions.neural_lm_rerank", false, false, true)
                ctx.isPasswordOrRestrictedField -> EffectiveResolution(
                    "suggestions.neural_lm_rerank", true, false, false,
                    "Disabled in password or restricted text fields"
                )
                ctx.isRawModeApp -> EffectiveResolution(
                    "suggestions.neural_lm_rerank", true, false, false,
                    "Disabled in raw typing mode apps"
                )
                else -> EffectiveResolution("suggestions.neural_lm_rerank", true, true, true)
            }
        }
    )

    val multiWordSlot2Enabled = SettingSpec(
        id = "suggestions.multi_word_slot2",
        storageKey = "suggestions_multi_word_slot2_enabled",
        domain = SettingDomain.SUGGESTIONS,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { false },
        title = "Multi-word phrase in Slot 2",
        summary = "Offers a confidence-gated 2- to 3-word phrase (up to 22 characters) in the third suggestion slot without diluting Slots 1 and 2.",
        deepLinkId = SettingLinkIds.AUTO_CORRECTION_SUGGESTIONS,
        searchKeywords = listOf("phrase", "multiword", "slot", "prediction", "sequence"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.EXCLUDE,
        effectivenessResolver = { stored, ctx ->
            when {
                !stored -> EffectiveResolution("suggestions.multi_word_slot2", false, false, true)
                ctx.isPasswordOrRestrictedField -> EffectiveResolution(
                    "suggestions.multi_word_slot2", true, false, false,
                    "Suppressed in password or restricted text fields"
                )
                ctx.isRawModeApp -> EffectiveResolution(
                    "suggestions.multi_word_slot2", true, false, false,
                    "Suppressed because the active app is configured for raw typing mode"
                )
                ctx.isHardwareOnlyMode -> EffectiveResolution(
                    "suggestions.multi_word_slot2", true, false, false,
                    "Hidden while hardware-only mode is enabled"
                )
                else -> EffectiveResolution("suggestions.multi_word_slot2", true, true, true)
            }
        }
    )

    val doubleSpaceToPeriod = SettingSpec(
        id = "typing.double_space_to_period",
        storageKey = "double_space_to_period",
        domain = SettingDomain.TYPING,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { true },
        title = "Double-space inserts period",
        summary = "Pressing Space twice quickly inserts a period followed by a space.",
        deepLinkId = SettingLinkIds.TEXT_INPUT_DOUBLE_SPACE_TO_PERIOD,
        searchKeywords = listOf("double", "space", "period", "full stop", "punctuation"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val autoCapitalizeAfterPeriod = SettingSpec(
        id = "typing.auto_capitalize_after_period",
        storageKey = "auto_capitalize_after_period",
        domain = SettingDomain.TYPING,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { true },
        title = "Auto-capitalize after period",
        summary = "Arms one-shot Shift automatically after sentence-ending punctuation.",
        deepLinkId = SettingLinkIds.TEXT_INPUT_AUTO_CAPITALIZE_AFTER_PERIOD,
        searchKeywords = listOf("caps", "capitalize", "shift", "sentence", "period"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val autoCapitalizeFirstLetter = SettingSpec(
        id = "typing.auto_capitalize_first_letter",
        storageKey = "auto_capitalize_first_letter",
        domain = SettingDomain.TYPING,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { true },
        title = "Auto-capitalize first letter",
        summary = "Arms one-shot Shift automatically at the start of a text field.",
        deepLinkId = SettingLinkIds.TEXT_INPUT_AUTO_CAPITALIZE,
        searchKeywords = listOf("caps", "capitalize", "first", "letter", "shift"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val autoCapitalizeRespectManualShiftOff = SettingSpec(
        id = "typing.auto_capitalize_respect_manual_shift_off",
        storageKey = "auto_capitalize_respect_manual_shift_off",
        domain = SettingDomain.TYPING,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { true },
        title = "Respect manual Shift off",
        summary = "Keeps Shift off if you manually cancel auto-capitalization.",
        deepLinkId = SettingLinkIds.TEXT_INPUT_AUTO_CAPITALIZE_RESPECT_MANUAL_SHIFT_OFF,
        searchKeywords = listOf("caps", "capitalize", "manual", "shift", "cancel"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.EXCLUDE
    )

    val autoCapitalizeRestrictedFields = SettingSpec(
        id = "typing.auto_capitalize_restricted_fields",
        storageKey = "auto_capitalize_restricted_fields",
        domain = SettingDomain.TYPING,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { false },
        title = "Auto-capitalize in restricted fields",
        summary = "Allows auto-capitalization even in search bars and email or URL fields.",
        deepLinkId = SettingLinkIds.TEXT_INPUT_AUTO_CAPITALIZE_RESTRICTED_FIELDS,
        searchKeywords = listOf("caps", "capitalize", "restricted", "search", "url"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.EXCLUDE
    )

    val spacedHyphenToEnDash = SettingSpec(
        id = "typing.spaced_hyphen_to_en_dash",
        storageKey = "spaced_hyphen_to_en_dash",
        domain = SettingDomain.TYPING,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { false },
        title = "Spaced hyphen to dash",
        summary = "Turns a hyphen surrounded by spaces into an en-dash or em-dash.",
        deepLinkId = SettingLinkIds.TEXT_INPUT_SPACED_HYPHEN_TO_EN_DASH,
        searchKeywords = listOf("hyphen", "dash", "en-dash", "em-dash", "punctuation"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val midWordQuoteToApostrophe = SettingSpec(
        id = "typing.mid_word_quote_to_apostrophe",
        storageKey = "mid_word_quote_to_apostrophe",
        domain = SettingDomain.TYPING,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { false },
        title = "Mid-word quote to apostrophe",
        summary = "Converts a quote typed inside a word into an apostrophe.",
        deepLinkId = SettingLinkIds.TEXT_INPUT_MID_WORD_QUOTE_TO_APOSTROPHE,
        searchKeywords = listOf("quote", "apostrophe", "contraction", "punctuation"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val frenchPunctuationSpacing = SettingSpec(
        id = "typing.french_punctuation_spacing",
        storageKey = "french_punctuation_spacing",
        domain = SettingDomain.TYPING,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { false },
        title = "French punctuation spacing",
        summary = "Inserts a space before double punctuation marks like : ; ! ?.",
        deepLinkId = SettingLinkIds.TEXT_INPUT_FRENCH_PUNCTUATION_SPACING,
        searchKeywords = listOf("french", "punctuation", "spacing", "colon", "semicolon"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val frenchPunctuationOnlyFrench = SettingSpec(
        id = "typing.french_punctuation_only_french",
        storageKey = "french_punctuation_only_french",
        domain = SettingDomain.TYPING,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { false },
        title = "French spacing only on French layouts",
        summary = "Limits French punctuation spacing to French keyboard subtypes.",
        deepLinkId = SettingLinkIds.TEXT_INPUT_FRENCH_PUNCTUATION_ONLY_FRENCH,
        searchKeywords = listOf("french", "punctuation", "layout", "language"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val commaSpace = SettingSpec(
        id = "typing.comma_space",
        storageKey = "comma_space",
        domain = SettingDomain.TYPING,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { false },
        title = "Auto-space after comma",
        summary = "Inserts a space automatically after typing a comma.",
        deepLinkId = SettingLinkIds.TEXT_INPUT_COMMA_SPACE,
        searchKeywords = listOf("comma", "space", "punctuation"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val autoSpaceAfterSuggestion = SettingSpec(
        id = "typing.auto_space_after_suggestion",
        storageKey = "auto_space_after_suggestion",
        domain = SettingDomain.TYPING,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { true },
        title = "Auto-space after suggestion",
        summary = "Appends a trailing space after accepting a word suggestion.",
        deepLinkId = SettingLinkIds.TEXT_INPUT_AUTO_SPACE_AFTER_SUGGESTION,
        searchKeywords = listOf("space", "suggestion", "trailing", "word"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.EXCLUDE
    )

    val backspaceAtStartDelete = SettingSpec(
        id = "modifiers.backspace_at_start_delete",
        storageKey = "backspace_at_start_delete",
        domain = SettingDomain.MODIFIERS,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { false },
        title = "Backspace at line start deletes forward",
        summary = "Deletes the character ahead of the cursor when pressing Backspace at the start of a line.",
        deepLinkId = SettingLinkIds.TEXT_INPUT_BACKSPACE_AT_START_DELETE,
        searchKeywords = listOf("backspace", "forward", "delete", "line", "start"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    val symAutoCloseOnTouch = SettingSpec(
        id = "modifiers.sym_auto_close_on_touch",
        storageKey = "sym_auto_close_on_touch",
        domain = SettingDomain.MODIFIERS,
        codec = SettingCodec.BooleanCodec,
        defaultResolver = { true },
        title = "Auto-close SYM on touch",
        summary = "Closes the SYM layer after tapping an on-screen symbol key.",
        deepLinkId = SettingLinkIds.SYM_AUTO_CLOSE_TOUCH,
        searchKeywords = listOf("sym", "touch", "close", "symbols"),
        syncScope = SyncScope.SHARED,
        backupPolicy = BackupPolicy.INCLUDE,
        directBootPolicy = DirectBootPolicy.MIRROR
    )

    // --- Curated Capability Recipes ---
    val recipes: List<CapabilityRecipe> = listOf(
        CapabilityRecipe(
            id = "recipe.hardware_only_minimal",
            title = "Distraction-free hardware-only typing",
            summary = "Hides the keyboard bar and system caption bar while keeping a floating modifier badge beside the cursor.",
            keywords = listOf("hardware", "minimal", "hide", "bar", "badge", "fullscreen"),
            settingIds = listOf(hardwareOnlyMode.id, hideImeCaptionBar.id, caretModifierBadge.id),
            recommendedChanges = mapOf(
                hardwareOnlyMode.id to true,
                hideImeCaptionBar.id to true,
                caretModifierBadge.id to true
            ),
            prerequisites = listOf("Floating cursor badge requires Android's Display over other apps permission.")
        ),
        CapabilityRecipe(
            id = "recipe.hardware_power_typing",
            title = "Hardware keyboard power typing setup",
            summary = "Enables Shift/Alt forward-delete, layout-aware Ctrl shortcuts, auto-capitalization, and bottom-strip modifier indicators.",
            keywords = listOf("hardware", "forward delete", "shortcuts", "led", "power typing"),
            settingIds = listOf(
                shiftBackspaceDelete.id,
                altBackspaceDelete.id,
                layoutAwareCtrlShortcuts.id,
                autoCapitalizeFirstLetter.id,
                modifierIndicatorMode.id
            ),
            recommendedChanges = mapOf(
                shiftBackspaceDelete.id to true,
                altBackspaceDelete.id to true,
                layoutAwareCtrlShortcuts.id to true,
                autoCapitalizeFirstLetter.id to true,
                modifierIndicatorMode.id to "bottom_strip"
            )
        ),
        CapabilityRecipe(
            id = "recipe.variations_priority_slim",
            title = "Compact slim bar prioritizing accents",
            summary = "Uses the slim toolbar profile and shows character variations ahead of word suggestions in the shared row.",
            keywords = listOf("slim", "compact", "variations", "accents", "shared row"),
            settingIds = listOf(slimModeOverride.id, sharedRowVariationsFirst.id, hardwareOnlyMode.id),
            recommendedChanges = mapOf(
                hardwareOnlyMode.id to false,
                slimModeOverride.id to "slim",
                sharedRowVariationsFirst.id to true
            )
        )
    )

    val specs: List<SettingSpec<*>> = listOf(
        clearAltOnSpace,
        altModifierBinding,
        symAutoClose,
        navModeEnabled,
        navModeCtrlHoldEnabled,
        layoutAwareCtrlShortcuts,
        shiftBackspaceDelete,
        altBackspaceDelete,
        hardwareOnlyMode,
        hideImeCaptionBar,
        sharedRowVariationsFirst,
        slimModeOverride,
        modifierIndicatorMode,
        caretModifierBadge,
        keyboardBarTextScale,
        eInkMode,
        suggestionsEnabled,
        autoCorrectEnabled,
        compoundSuggestionsEnabled,
        compoundAutocorrectEnabled,
        neuralLmRerankEnabled,
        multiWordSlot2Enabled,
        doubleSpaceToPeriod,
        autoCapitalizeAfterPeriod,
        autoCapitalizeFirstLetter,
        autoCapitalizeRespectManualShiftOff,
        autoCapitalizeRestrictedFields,
        spacedHyphenToEnDash,
        midWordQuoteToApostrophe,
        frenchPunctuationSpacing,
        frenchPunctuationOnlyFrench,
        commaSpace,
        autoSpaceAfterSuggestion,
        backspaceAtStartDelete,
        symAutoCloseOnTouch
    )

    fun directBootMirroredStorageKeys(): Set<String> =
        specs.filter { it.directBootPolicy == DirectBootPolicy.MIRROR }.map { it.storageKey }.toSet()

    fun createRegistry(): SettingsRegistry = SettingsRegistry(
        specs = specs,
        recipes = recipes
    )
}
