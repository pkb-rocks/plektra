package rocks.pkb.plektra

import android.content.Context
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import rocks.pkb.plektra.dictionaries.ModelRepositoryManager
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils.localeString
import java.util.Locale

/** Keep the hardware layout and Android's selected IME unchanged during setup. */
internal data class WritingStyle(val locale: String, val layout: String) {
    fun languages(context: Context): List<String> {
        val main = SettingsManager.primaryWritingLanguage(context, locale, layout)
        val additional = SettingsManager.getAdditionalSuggestionLocalesForInputStyle(context, locale, layout)
        return (listOf(main) + additional).map { Locale.forLanguageTag(it.replace('_', '-')).language }
            .filter { it.isNotBlank() }.distinct()
    }

    fun select(context: Context, languages: List<String>) {
        if (languages.isEmpty()) return
        SettingsManager.setAdditionalSuggestionLocalesForInputStyle(
            context, locale, layout, languages.drop(1), primary = languages.first()
        )
    }

    fun suggestForAppLanguage(context: Context, tag: String?) {
        if (tag == null || SettingsManager.isTutorialCompleted(context) ||
            SettingsManager.hasWritingPreferences(context)
        ) return
        if (tag in writingChoices(context)) select(context, listOf(tag))
    }

    companion object {
        fun current(context: Context): WritingStyle =
            active(context) ?: WritingStyle(
                context.applicationContext.resources.configuration.locales[0].toLanguageTag(),
                SettingsManager.getKeyboardLayout(context)
            )

        fun active(context: Context): WritingStyle? {
            val current = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            val subtype = if (current?.substringBefore('/') == context.packageName) {
                context.getSystemService(InputMethodManager::class.java)?.currentInputMethodSubtype
            } else null
            val locale = subtype?.localeString()?.takeIf(String::isNotBlank) ?: return null
            return WritingStyle(locale, AdditionalSubtypeUtils.resolveInputStyleLayout(context.assets, context, subtype))
        }
    }
}

private fun writingChoices(context: Context): List<String> =
    (ModelRepositoryManager.offlineCatalog(context).items.flatMap { it.languages } +
        getAvailableInputStyleLocales(context).map { it.substringBefore('-').substringBefore('_') })
        .filter { it.length in 2..3 && it.all(Char::isLetter) }.distinct()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WritingLanguagesPicker() {
    val context = LocalContext.current
    val style = remember(context) { WritingStyle.current(context) }
    val uiLocale = context.resources.configuration.locales[0]
    val choices = remember(style, uiLocale) {
        writingChoices(context)
            .associateWith { Locale.forLanguageTag(it).getDisplayLanguage(uiLocale) }
            .toList().sortedBy { it.second }.toMap()
    }
    var selected by remember(style) { mutableStateOf(style.languages(context).filter { it in choices }) }
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = selected.joinToString { choices.getValue(it) },
            onValueChange = {},
            readOnly = true,
            modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable),
            label = { Text(stringResource(R.string.writing_languages)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) }
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            choices.forEach { (tag, label) ->
                val checked = tag in selected
                DropdownMenuItem(
                    text = { Text(label) },
                    leadingIcon = { Checkbox(checked = checked, onCheckedChange = null) },
                    enabled = !checked || selected.size > 1,
                    onClick = {
                        selected = if (checked) selected - tag else selected + tag
                        style.select(context, selected)
                    }
                )
            }
        }
    }
}
