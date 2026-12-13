package rocks.pkb.plektra

import android.content.Context

enum class KeyboardBarArrangement { SUGGESTIONS_FIRST, ACTIONS_FIRST, SHARED }

data class KeyboardBarProfile(
    val suggestions: Boolean,
    val actions: Boolean,
    val bottomIndicators: Boolean,
    val androidIndicators: Boolean,
    val inlineIndicators: Boolean
)

/** Content and order are independent of the geometry of the current device. */
data class KeyboardBarConfiguration(
    val suggestions: Boolean,
    val actions: Boolean,
    val bottomIndicators: Boolean,
    val androidIndicators: Boolean,
    val inlineIndicators: Boolean,
    val arrangement: KeyboardBarArrangement = KeyboardBarArrangement.SUGGESTIONS_FIRST,
    val slimProfile: KeyboardBarProfile = KeyboardBarProfile(
        suggestions, false, bottomIndicators, androidIndicators, inlineIndicators)
) {
    /**
     * Slim always uses the combined row: its menu buttons live in that row, so a separate actions
     * row would stack a second, full-size bar with the normal profile's buttons.
     */
    fun presentation(slim: Boolean): KeyboardBarPresentation {
        val profile = if (slim) slimProfile else KeyboardBarProfile(
            suggestions, actions, bottomIndicators, androidIndicators, inlineIndicators)
        return KeyboardBarPresentation(profile.suggestions, profile.actions, profile.bottomIndicators,
            profile.inlineIndicators && profile.suggestions, profile.androidIndicators,
            if (slim) KeyboardBarArrangement.SHARED else arrangement)
    }

    companion object {
        private const val PREFIX = "keyboard_bar_slim_"
        fun activePresentation(context: Context, software: Boolean = false): KeyboardBarPresentation =
            read(context, software).presentation(SettingsManager.getSlimModeActive(context))

        fun read(context: Context, software: Boolean = false): KeyboardBarConfiguration {
            val prefs = SettingsManager.getPreferences(context)
            val suggestions = SettingsManager.getSuggestionsEnabled(context)
            val bottom = SettingsManager.getModifierIndicatorShowsBottomStrip(context)
            val android = SettingsManager.getModifierIndicatorShowsMenuBar(context)
            val inline = SettingsManager.getModifierIndicatorShowsStatusBar(context)
            val normalExplicit = SettingsManager.hasExplicitBottomIndicator(context)
            if (!prefs.contains(PREFIX + "suggestions")) {
                setSlimProfile(context, KeyboardBarProfile(suggestions, false, bottom, android, inline),
                    bottomExplicit = normalExplicit)
            }
            // Both profiles start with the bottom strip on hardware keyboards only.
            val normalRail = bottom && (!software || normalExplicit)
            val slimRail = prefs.getBoolean(PREFIX + "bottom", bottom) &&
                (!software || prefs.getBoolean(PREFIX + "bottom_explicit",
                    normalExplicit))
            return KeyboardBarConfiguration(suggestions, SettingsManager.areStatusBarVariationsEnabled(context),
                normalRail, android, inline,
                KeyboardBarArrangement.entries.firstOrNull {
                    it.name == prefs.getString("keyboard_bar_arrangement", null)
                } ?: KeyboardBarArrangement.SUGGESTIONS_FIRST,
                KeyboardBarProfile(prefs.getBoolean(PREFIX + "suggestions", suggestions),
                    prefs.getBoolean(PREFIX + "actions", false),
                    slimRail,
                    prefs.getBoolean(PREFIX + "android", android),
                    prefs.getBoolean(PREFIX + "inline", inline)))
        }

        fun setArrangement(context: Context, arrangement: KeyboardBarArrangement) {
            SettingsManager.getPreferences(context).edit()
                .putString("keyboard_bar_arrangement", arrangement.name).apply()
        }

        fun setSlimProfile(context: Context, profile: KeyboardBarProfile, bottomExplicit: Boolean = true) {
            SettingsManager.getPreferences(context).edit()
                .putBoolean(PREFIX + "suggestions", profile.suggestions)
                .putBoolean(PREFIX + "actions", profile.actions)
                .putBoolean(PREFIX + "bottom", profile.bottomIndicators)
                .putBoolean(PREFIX + "bottom_explicit", bottomExplicit)
                .putBoolean(PREFIX + "android", profile.androidIndicators)
                .putBoolean(PREFIX + "inline", profile.inlineIndicators).apply()
        }
    }
}

data class KeyboardBarPresentation(
    val suggestions: Boolean,
    val actions: Boolean,
    val bottomIndicators: Boolean,
    val inlineIndicators: Boolean,
    val androidIndicators: Boolean = false,
    val arrangement: KeyboardBarArrangement = KeyboardBarArrangement.SUGGESTIONS_FIRST
) {
    val hasPersistentContent: Boolean get() = suggestions || actions || bottomIndicators
}
