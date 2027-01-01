package rocks.pkb.plektra

import android.content.Context
import android.content.res.Resources

/** The welcome page can run before Android has assigned Plektra its first subtype. */
internal object WritingSetupSelection {
    private const val PENDING = "pending_writing_languages"

    fun pending(context: Context) =
        SettingsManager.getPreferences(context).getString(PENDING, null)?.split(',')

    fun read(context: Context, choices: List<String>): List<String> {
        val active = WritingStyle.active(context)
        if (active != null) bindFirstSubtype(context, active)
        pending(context)?.let { return it }
        val style = active ?: WritingStyle.current(context)
        if (SettingsManager.hasWritingSelection(context, style) || SettingsManager.isTutorialCompleted(context)) {
            return style.languages(context)
        }
        val system = Resources.getSystem().configuration.locales
        val language = (0 until system.size()).map { system[it].language }.firstOrNull { it in choices }
        val initial = listOf(language ?: choices.firstOrNull { it == "en" } ?: choices.first())
        // Continuing without touching the chips accepts the suggested writing language.
        select(context, initial)
        return initial
    }

    fun select(context: Context, languages: List<String>) {
        val active = WritingStyle.active(context)
        val prefs = SettingsManager.getPreferences(context)
        if (active == null) {
            val fallback = WritingStyle.current(context)
            if (SettingsManager.hasWritingSelection(context, fallback)) {
                fallback.select(context, languages)
            } else {
                prefs.edit().putString(PENDING, languages.joinToString(",")).apply()
            }
        } else {
            prefs.edit().remove(PENDING).apply()
            active.select(context, languages)
        }
    }

    fun bindFirstSubtype(context: Context, style: WritingStyle) {
        val languages = pending(context) ?: return
        // Consume before changing the style as preference listeners may immediately read it again.
        SettingsManager.getPreferences(context).edit().remove(PENDING).apply()
        if (!SettingsManager.hasWritingSelection(context, style)) style.select(context, languages)
    }
}
