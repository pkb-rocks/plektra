package rocks.pkb.plektra.core.suggestions

import android.content.Context
import java.util.Locale
import rocks.pkb.plektra.KeyboardBarConfiguration
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.inputmethod.AutoCorrector

/**
 * Whether any feature needs the suggestion dictionaries in memory. This follows settings and the
 * keyboard in use, never the focused field: a password field must not unload them.
 * [extraLocales] are the additional suggestion languages of the active input style.
 */
internal fun dictionariesNeeded(
    context: Context,
    softwareKeyboardInUse: () -> Boolean,
    locale: Locale,
    extraLocales: List<Locale>
): Boolean {
    if (SettingsManager.isExperimentalSuggestionsEnabled(context) &&
        // Suggestions in the bar of the active profile, or dictionary corrections at Space and Enter.
        (KeyboardBarConfiguration.activePresentation(context).suggestions ||
            SettingsManager.getAutoReplaceOnSpaceEnter(context))
    ) return true
    // On-screen key correction weighs the keys around a tap by the words of the dictionary.
    if (SettingsManager.getSoftwareKeyboardKeyCorrectionEnabled(context) && softwareKeyboardInUse()) return true
    // Exact text replacements work without a dictionary, except for bundled rules of one
    // language, which are withheld for words of another active language.
    return SettingsManager.getAutoCorrectEnabled(context) && AutoCorrector.bundledRulesNeedDictionaries(
        context,
        (extraLocales + locale).mapTo(HashSet()) { it.language }
    )
}
