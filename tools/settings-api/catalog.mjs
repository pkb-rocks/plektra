// Declarative Plektra Settings Catalog & Curated Capability Recipes
// Mirrors app/src/main/java/rocks/pkb/plektra/settings/SettingsDomains.kt

export const SETTINGS_SPECS = [
  {
    id: "modifiers.clear_alt_on_space",
    storageKey: "clear_alt_on_space",
    domain: "modifiers",
    type: "boolean",
    defaultValue: true,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "text_input.clear_alt_on_space",
    title: "Clear Alt on Space",
    summary: "Automatically clears a one-shot Alt modifier when pressing Space.",
    keywords: ["alt", "space", "modifier", "clear", "latch"]
  },
  {
    id: "modifiers.alt_binding",
    storageKey: "alt_modifier_binding",
    domain: "modifiers",
    type: "string",
    defaultValue: "device_sym:auto",
    validate: (v) =>
      ["device_sym:auto", "sym:first_enabled", "sym:emoji", "sym:symbols"].includes(v) ||
      (v.startsWith("device_sym:") && v.slice("device_sym:".length).trim().length > 0),
    syncScope: "device_override",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "modifiers.alt_binding",
    title: "Alt key layer binding",
    summary: "Selects which character layer the physical Alt key activates.",
    keywords: ["alt", "sym", "layer", "symbols", "emoji"]
  },
  {
    id: "modifiers.sym_auto_close",
    storageKey: "sym_auto_close",
    domain: "modifiers",
    type: "boolean",
    defaultValue: true,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "sym.auto_close",
    title: "Auto-close SYM layer",
    summary: "Closes the SYM symbol layer automatically after inserting a character.",
    keywords: ["sym", "close", "symbols", "layer"]
  },
  {
    id: "modifiers.nav_mode_enabled",
    storageKey: "nav_mode_enabled",
    domain: "modifiers",
    type: "boolean",
    defaultValue: true,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "nav_mode.enabled",
    title: "Navigation Mode",
    summary: "Allows double-tapping Ctrl to latch Navigation Mode for cursor and shortcut keys.",
    keywords: ["nav", "navigation", "ctrl", "cursor", "arrows", "latch"]
  },
  {
    id: "modifiers.nav_mode_ctrl_hold",
    storageKey: "nav_mode_ctrl_hold_enabled",
    domain: "modifiers",
    type: "boolean",
    defaultValue: false,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "nav_mode.ctrl_hold",
    title: "Hold Ctrl for Navigation",
    summary: "Enables navigation shortcuts while holding the physical Ctrl key.",
    keywords: ["nav", "ctrl", "hold", "shortcuts"]
  },
  {
    id: "modifiers.layout_aware_ctrl_shortcuts",
    storageKey: "layout_aware_ctrl_shortcuts",
    domain: "modifiers",
    type: "boolean",
    defaultValue: false,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "nav_mode.layout_aware_ctrl_shortcuts",
    title: "Layout-aware Ctrl shortcuts",
    summary: "Maps Ctrl+C/V/X/A/Z according to the active keyboard layout (e.g. QWERTZ Y/Z).",
    keywords: ["ctrl", "shortcuts", "qwertz", "azerty", "layout"]
  },
  {
    id: "modifiers.shift_backspace_delete",
    storageKey: "shift_backspace_delete",
    domain: "modifiers",
    type: "boolean",
    defaultValue: false,
    syncScope: "device_override",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "text_input.shift_backspace_delete",
    title: "Shift + Backspace forward delete",
    summary: "Deletes the character in front of the cursor when pressing Shift + Backspace.",
    keywords: ["shift", "backspace", "delete", "forward", "hardware"]
  },
  {
    id: "modifiers.alt_backspace_delete",
    storageKey: "alt_backspace_delete",
    domain: "modifiers",
    type: "boolean",
    defaultValue: false,
    syncScope: "device_override",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "text_input.alt_backspace_delete",
    title: "Alt + Backspace forward delete",
    summary: "Deletes the character in front of the cursor when pressing Alt + Backspace.",
    keywords: ["alt", "backspace", "delete", "forward", "hardware"]
  },
  {
    id: "bar.hardware_only_mode",
    storageKey: "hardware_only_mode",
    domain: "bar_appearance",
    type: "boolean",
    defaultValue: false,
    syncScope: "device_override",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "status_bar.hardware_only",
    title: "Hardware-only mode",
    summary: "Hides all Plektra on-screen surfaces (keyboard bar, panels, and touch keyboard) for pure hardware typing.",
    keywords: ["hardware", "hide", "minimal", "bar", "surface", "invisible"],
    sideEffects: ["Hides keyboard bar, suggestions strip, and on-screen keyboard while active"]
  },
  {
    id: "bar.hide_ime_caption_bar",
    storageKey: "hide_ime_caption_bar",
    domain: "bar_appearance",
    type: "boolean",
    defaultValue: false,
    syncScope: "device_override",
    backupPolicy: "include",
    directBoot: false,
    writeAccess: "user_and_api",
    deepLinkId: "keyboard_bar.hide_ime_caption_bar",
    title: "Hide Android IME caption bar",
    summary: "Requests hiding Android's bottom keyboard-switcher/back strip under Plektra.",
    keywords: ["caption", "navigation", "bottom", "strip", "hide"]
  },
  {
    id: "bar.shared_row_variations_first",
    storageKey: "shared_row_variations_first",
    domain: "bar_appearance",
    type: "boolean",
    defaultValue: false,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "keyboard_bar.shared_row_variations_first",
    title: "Variations before suggestions in shared row",
    summary: "Gives character variations priority over word suggestions when both share one toolbar row.",
    keywords: ["variations", "suggestions", "shared", "row", "priority"],
    effectivenessRule: (stored, ctx) => {
      if (ctx?.isHardwareOnlyMode) {
        return {
          effectiveValue: false,
          isEffective: false,
          reason: "Inactive while hardware-only mode hides the keyboard bar"
        };
      }
      return { effectiveValue: stored, isEffective: true, reason: null };
    }
  },
  {
    id: "bar.slim_mode_override",
    storageKey: "slim_mode_override",
    domain: "bar_appearance",
    type: "string",
    defaultValue: "full_status_bar",
    allowedValues: ["slim", "full_status_bar"],
    syncScope: "device_override",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "main.status_bar_buttons",
    title: "Slim bar profile",
    summary: "Chooses between full status bar and compact Slim keyboard bar density.",
    keywords: ["slim", "compact", "normal", "bar", "height"]
  },
  {
    id: "bar.modifier_indicator_mode",
    storageKey: "modifier_indicator_mode",
    domain: "bar_appearance",
    type: "string",
    defaultValue: "bottom_strip",
    validate: (v) => {
      if (["off", "bottom", "bottom_and_menu", "menu"].includes(v)) return true;
      const tokens = v.split(",").map((s) => s.trim()).filter(Boolean);
      return tokens.length > 0 && tokens.every((t) => ["bottom_strip", "menu_bar", "status_bar"].includes(t));
    },
    syncScope: "device_override",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "main.status_bar_buttons",
    title: "Modifier indicator style",
    summary: "Controls whether active Shift/Alt/Ctrl/SYM states appear as bottom strip LEDs, menu bar, status bar, or off.",
    keywords: ["led", "modifier", "indicator", "light", "status"]
  },
  {
    id: "bar.caret_modifier_badge",
    storageKey: "caret_modifier_badge",
    domain: "bar_appearance",
    type: "boolean",
    defaultValue: false,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: false,
    writeAccess: "user_and_api",
    deepLinkId: "main.status_bar_buttons",
    title: "Floating cursor modifier badge",
    summary: "Shows active or locked modifier symbols floating right beside the text cursor.",
    keywords: ["caret", "cursor", "badge", "floating", "modifier"]
  },
  {
    id: "bar.text_scale",
    storageKey: "keyboard_bar_text_scale",
    domain: "bar_appearance",
    type: "float",
    defaultValue: 1.0,
    range: { min: 0.75, max: 1.5 },
    syncScope: "device_override",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "main.status_bar_buttons",
    title: "Keyboard bar text scale",
    summary: "Scales suggestion and variation label text size in the keyboard toolbar.",
    keywords: ["font", "size", "scale", "text", "bar"]
  },
  {
    id: "bar.e_ink_mode",
    storageKey: "e_ink_mode",
    domain: "bar_appearance",
    type: "string",
    defaultValue: "auto",
    allowedValues: ["auto", "on", "off"],
    syncScope: "device_override",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "app_appearance.e_ink_mode",
    title: "E-Ink mode",
    summary: "Uses the ePaper keyboard theme by default and disables keyboard UI animations, transitions, ripples, and decorative redraws.",
    keywords: ["e-ink", "eink", "epaper", "boox", "onyx", "animations", "refresh", "display"],
    effectivenessRule: (stored, ctx) => {
      if (stored === "on" || stored === "off") return { effectiveValue: stored, isEffective: true, reason: null };
      return ctx?.isEInkDevice
        ? { effectiveValue: "on", isEffective: true, reason: "Active automatically on a detected E-Ink device" }
        : { effectiveValue: "off", isEffective: true, reason: "Inactive automatically because no E-Ink device was detected" };
    }
  },
  {
    id: "suggestions.enabled",
    storageKey: "suggestions_enabled",
    domain: "suggestions",
    type: "boolean",
    defaultValue: true,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: false,
    writeAccess: "user_and_api",
    deepLinkId: "auto_correction.suggestions",
    title: "Word suggestions",
    summary: "Displays predictive word completions in the keyboard bar as you type.",
    keywords: ["suggestions", "predictions", "completions", "words"],
    effectivenessRule: (stored, ctx) => {
      if (!stored) return { effectiveValue: false, isEffective: true, reason: null };
      if (ctx?.isPasswordOrRestrictedField) {
        return { effectiveValue: false, isEffective: false, reason: "Suppressed in password or restricted text fields" };
      }
      if (ctx?.isRawModeApp) {
        return { effectiveValue: false, isEffective: false, reason: "Suppressed in raw typing mode apps" };
      }
      if (ctx?.isHardwareOnlyMode) {
        return { effectiveValue: false, isEffective: false, reason: "Hidden while hardware-only mode is enabled" };
      }
      return { effectiveValue: true, isEffective: true, reason: null };
    }
  },
  {
    id: "suggestions.auto_correct",
    storageKey: "auto_correct_enabled",
    domain: "suggestions",
    type: "boolean",
    defaultValue: true,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: false,
    writeAccess: "user_and_api",
    deepLinkId: "auto_correction.text_replacements",
    title: "Auto-correction",
    summary: "Replaces mistyped words automatically on word boundaries.",
    keywords: ["autocorrect", "typo", "replace", "spelling"],
    effectivenessRule: (stored, ctx) => {
      if (!stored) return { effectiveValue: false, isEffective: true, reason: null };
      if (ctx?.isPasswordOrRestrictedField) {
        return { effectiveValue: false, isEffective: false, reason: "Disabled in password or restricted text fields" };
      }
      if (ctx?.isRawModeApp) {
        return { effectiveValue: false, isEffective: false, reason: "Disabled in raw typing mode apps" };
      }
      return { effectiveValue: true, isEffective: true, reason: null };
    }
  },
  {
    id: "suggestions.personalization",
    storageKey: "suggestions_personalization_enabled",
    domain: "suggestions",
    type: "boolean",
    defaultValue: true,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: false,
    writeAccess: "user_and_api",
    deepLinkId: "auto_correction.suggestions_personalization",
    title: "Personalized suggestions",
    summary: "Learns personal next-word pairs and word frequency locally on device.",
    keywords: ["personalize", "privacy", "learn", "suggestions", "ngram"]
  },
  {
    id: "suggestions.compound_suggestions",
    storageKey: "suggestions_compound_enabled",
    domain: "suggestions",
    type: "boolean",
    defaultValue: true,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: false,
    writeAccess: "user_and_api",
    deepLinkId: "auto_correction.suggestions",
    title: "Compound word suggestions",
    summary: "Splits and repairs long German compounds and subwords in the suggestion bar without silent replacement.",
    keywords: ["compound", "komposita", "subword", "suggestions", "german"],
    effectivenessRule: (stored, ctx) => {
      if (!stored) return { effectiveValue: false, isEffective: true, reason: null };
      if (ctx?.isPasswordOrRestrictedField) {
        return { effectiveValue: false, isEffective: false, reason: "Suppressed in password or restricted text fields" };
      }
      if (ctx?.isRawModeApp) {
        return { effectiveValue: false, isEffective: false, reason: "Suppressed because the active app is configured for raw typing mode" };
      }
      if (ctx?.isHardwareOnlyMode) {
        return { effectiveValue: false, isEffective: false, reason: "Hidden while hardware-only mode is enabled" };
      }
      return { effectiveValue: true, isEffective: true, reason: null };
    }
  },
  {
    id: "suggestions.compound_autocorrect",
    storageKey: "suggestions_compound_autocorrect_enabled",
    domain: "suggestions",
    type: "boolean",
    defaultValue: true,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: false,
    writeAccess: "user_and_api",
    deepLinkId: "auto_correction.languages",
    title: "Compound auto-replace",
    summary: "Automatically replaces high-confidence typos inside German compound words while protecting novel compounds.",
    keywords: ["compound", "komposita", "autocorrect", "replace", "subword"],
    effectivenessRule: (stored, ctx) => {
      if (!stored) return { effectiveValue: false, isEffective: true, reason: null };
      if (ctx?.isPasswordOrRestrictedField) {
        return { effectiveValue: false, isEffective: false, reason: "Disabled in password or restricted text fields" };
      }
      if (ctx?.isRawModeApp) {
        return { effectiveValue: false, isEffective: false, reason: "Disabled in raw typing mode apps" };
      }
      return { effectiveValue: true, isEffective: true, reason: null };
    }
  },
  {
    id: "suggestions.neural_lm_rerank",
    storageKey: "suggestions_neural_lm_rerank_enabled",
    domain: "suggestions",
    type: "boolean",
    defaultValue: true,
    syncScope: "device_override",
    backupPolicy: "exclude",
    directBoot: false,
    writeAccess: "user_and_api",
    deepLinkId: "language.models",
    title: "On-device neural reranking (experimental)",
    summary: "Uses a sideloaded local ONNX KV-cache language model under the 65 ms deadline to rerank candidates and predict next words.",
    keywords: ["neural", "onnx", "lm", "rerank", "ai", "experimental"],
    effectivenessRule: (stored, ctx) => {
      if (!stored) return { effectiveValue: false, isEffective: true, reason: null };
      if (ctx?.isPasswordOrRestrictedField) {
        return { effectiveValue: false, isEffective: false, reason: "Disabled in password or restricted text fields" };
      }
      if (ctx?.isRawModeApp) {
        return { effectiveValue: false, isEffective: false, reason: "Disabled in raw typing mode apps" };
      }
      return { effectiveValue: true, isEffective: true, reason: null };
    }
  },
  {
    id: "suggestions.multi_word_slot2",
    storageKey: "suggestions_multi_word_slot2_enabled",
    domain: "suggestions",
    type: "boolean",
    defaultValue: false,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: false,
    writeAccess: "user_and_api",
    deepLinkId: "auto_correction.suggestions",
    title: "Multi-word phrase in Slot 2",
    summary: "Offers a confidence-gated 2- to 3-word phrase (up to 22 characters) in the third suggestion slot without diluting Slots 1 and 2.",
    keywords: ["phrase", "multiword", "slot", "prediction", "sequence"],
    effectivenessRule: (stored, ctx) => {
      if (!stored) return { effectiveValue: false, isEffective: true, reason: null };
      if (ctx?.isPasswordOrRestrictedField) {
        return { effectiveValue: false, isEffective: false, reason: "Suppressed in password or restricted text fields" };
      }
      if (ctx?.isRawModeApp) {
        return { effectiveValue: false, isEffective: false, reason: "Suppressed because the active app is configured for raw typing mode" };
      }
      if (ctx?.isHardwareOnlyMode) {
        return { effectiveValue: false, isEffective: false, reason: "Hidden while hardware-only mode is enabled" };
      }
      return { effectiveValue: true, isEffective: true, reason: null };
    }
  },
  {
    id: "typing.double_space_to_period",
    storageKey: "double_space_to_period",
    domain: "typing",
    type: "boolean",
    defaultValue: true,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "text_input.double_space_to_period",
    title: "Double-space inserts period",
    summary: "Pressing Space twice quickly inserts a period followed by a space.",
    keywords: ["double", "space", "period", "full stop", "punctuation"]
  },
  {
    id: "typing.auto_capitalize_after_period",
    storageKey: "auto_capitalize_after_period",
    domain: "typing",
    type: "boolean",
    defaultValue: true,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "text_input.auto_capitalize_after_period",
    title: "Auto-capitalize after period",
    summary: "Arms one-shot Shift automatically after sentence-ending punctuation.",
    keywords: ["caps", "capitalize", "shift", "sentence", "period"]
  },
  {
    id: "typing.auto_capitalize_first_letter",
    storageKey: "auto_capitalize_first_letter",
    domain: "typing",
    type: "boolean",
    defaultValue: true,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "text_input.auto_capitalize",
    title: "Auto-capitalize first letter",
    summary: "Arms one-shot Shift automatically at the start of a text field.",
    keywords: ["caps", "capitalize", "first", "letter", "shift"]
  },
  {
    id: "typing.auto_capitalize_respect_manual_shift_off",
    storageKey: "auto_capitalize_respect_manual_shift_off",
    domain: "typing",
    type: "boolean",
    defaultValue: true,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: false,
    writeAccess: "user_and_api",
    deepLinkId: "text_input.auto_capitalize_respect_manual_shift_off",
    title: "Respect manual Shift off",
    summary: "Keeps Shift off if you manually cancel auto-capitalization.",
    keywords: ["caps", "capitalize", "manual", "shift", "cancel"]
  },
  {
    id: "typing.auto_capitalize_restricted_fields",
    storageKey: "auto_capitalize_restricted_fields",
    domain: "typing",
    type: "boolean",
    defaultValue: false,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: false,
    writeAccess: "user_and_api",
    deepLinkId: "text_input.auto_capitalize_restricted_fields",
    title: "Auto-capitalize in restricted fields",
    summary: "Allows auto-capitalization even in search bars and email or URL fields.",
    keywords: ["caps", "capitalize", "restricted", "search", "url"]
  },
  {
    id: "typing.spaced_hyphen_to_en_dash",
    storageKey: "spaced_hyphen_to_en_dash",
    domain: "typing",
    type: "boolean",
    defaultValue: false,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "text_input.spaced_hyphen_to_en_dash",
    title: "Spaced hyphen to dash",
    summary: "Turns a hyphen surrounded by spaces into an en-dash or em-dash.",
    keywords: ["hyphen", "dash", "en-dash", "em-dash", "punctuation"]
  },
  {
    id: "typing.mid_word_quote_to_apostrophe",
    storageKey: "mid_word_quote_to_apostrophe",
    domain: "typing",
    type: "boolean",
    defaultValue: false,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "text_input.mid_word_quote_to_apostrophe",
    title: "Mid-word quote to apostrophe",
    summary: "Converts a quote typed inside a word into an apostrophe.",
    keywords: ["quote", "apostrophe", "contraction", "punctuation"]
  },
  {
    id: "typing.french_punctuation_spacing",
    storageKey: "french_punctuation_spacing",
    domain: "typing",
    type: "boolean",
    defaultValue: false,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "text_input.french_punctuation_spacing",
    title: "French punctuation spacing",
    summary: "Inserts a space before double punctuation marks like : ; ! ?.",
    keywords: ["french", "punctuation", "spacing", "colon", "semicolon"]
  },
  {
    id: "typing.french_punctuation_only_french",
    storageKey: "french_punctuation_only_french",
    domain: "typing",
    type: "boolean",
    defaultValue: false,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "text_input.french_punctuation_only_french",
    title: "French spacing only on French layouts",
    summary: "Limits French punctuation spacing to French keyboard subtypes.",
    keywords: ["french", "punctuation", "layout", "language"]
  },
  {
    id: "typing.comma_space",
    storageKey: "comma_space",
    domain: "typing",
    type: "boolean",
    defaultValue: false,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "text_input.comma_space",
    title: "Auto-space after comma",
    summary: "Inserts a space automatically after typing a comma.",
    keywords: ["comma", "space", "punctuation"]
  },
  {
    id: "typing.auto_space_after_suggestion",
    storageKey: "auto_space_after_suggestion",
    domain: "typing",
    type: "boolean",
    defaultValue: true,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: false,
    writeAccess: "user_and_api",
    deepLinkId: "text_input.auto_space_after_suggestion",
    title: "Auto-space after suggestion",
    summary: "Appends a trailing space after accepting a word suggestion.",
    keywords: ["space", "suggestion", "trailing", "word"]
  },
  {
    id: "modifiers.backspace_at_start_delete",
    storageKey: "backspace_at_start_delete",
    domain: "modifiers",
    type: "boolean",
    defaultValue: false,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "text_input.backspace_at_start_delete",
    title: "Backspace at line start deletes forward",
    summary: "Deletes the character ahead of the cursor when pressing Backspace at the start of a line.",
    keywords: ["backspace", "forward", "delete", "line", "start"]
  },
  {
    id: "modifiers.sym_auto_close_on_touch",
    storageKey: "sym_auto_close_on_touch",
    domain: "modifiers",
    type: "boolean",
    defaultValue: true,
    syncScope: "shared",
    backupPolicy: "include",
    directBoot: true,
    writeAccess: "user_and_api",
    deepLinkId: "sym.auto_close_touch",
    title: "Auto-close SYM on touch",
    summary: "Closes the SYM layer after tapping an on-screen symbol key.",
    keywords: ["sym", "touch", "close", "symbols"]
  }
];

export const CAPABILITY_RECIPES = [
  {
    id: "recipe.hardware_only_minimal",
    title: "Distraction-free hardware-only typing",
    summary: "Hides the keyboard bar and system caption bar while keeping a floating modifier badge beside the cursor.",
    keywords: ["hardware", "minimal", "hide", "bar", "badge", "fullscreen"],
    settingIds: ["bar.hardware_only_mode", "bar.hide_ime_caption_bar", "bar.caret_modifier_badge"],
    recommendedChanges: {
      "bar.hardware_only_mode": true,
      "bar.hide_ime_caption_bar": true,
      "bar.caret_modifier_badge": true
    },
    prerequisites: ["Floating cursor badge requires Android's Display over other apps permission."]
  },
  {
    id: "recipe.hardware_power_typing",
    title: "Hardware keyboard power typing setup",
    summary: "Enables Shift/Alt forward-delete, layout-aware Ctrl shortcuts, auto-capitalization, and bottom-strip modifier indicators.",
    keywords: ["hardware", "forward", "delete", "shortcuts", "led", "power typing"],
    settingIds: [
      "modifiers.shift_backspace_delete",
      "modifiers.alt_backspace_delete",
      "modifiers.layout_aware_ctrl_shortcuts",
      "typing.auto_capitalize_first_letter",
      "bar.modifier_indicator_mode"
    ],
    recommendedChanges: {
      "modifiers.shift_backspace_delete": true,
      "modifiers.alt_backspace_delete": true,
      "modifiers.layout_aware_ctrl_shortcuts": true,
      "typing.auto_capitalize_first_letter": true,
      "bar.modifier_indicator_mode": "bottom_strip"
    },
    prerequisites: []
  },
  {
    id: "recipe.variations_priority_slim",
    title: "Compact slim bar prioritizing accents",
    summary: "Uses the slim toolbar profile and shows character variations ahead of word suggestions in the shared row.",
    keywords: ["slim", "compact", "variations", "accents", "shared", "row"],
    settingIds: ["bar.hardware_only_mode", "bar.slim_mode_override", "bar.shared_row_variations_first"],
    recommendedChanges: {
      "bar.hardware_only_mode": false,
      "bar.slim_mode_override": "slim",
      "bar.shared_row_variations_first": true
    },
    prerequisites: []
  },
  {
    id: "recipe.privacy_no_personalization",
    title: "Privacy-first typing without learning",
    summary: "Keeps dictionary suggestions available while disabling local next-word personalization.",
    keywords: ["privacy", "personalize", "learn", "anonymous", "suggestions"],
    settingIds: ["suggestions.enabled", "suggestions.personalization"],
    recommendedChanges: {
      "suggestions.enabled": true,
      "suggestions.personalization": false
    },
    prerequisites: []
  }
];
