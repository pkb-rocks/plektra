package rocks.pkb.plektra

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import rocks.pkb.plektra.dictionaries.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-rUS")
class WritingLanguagesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val style = WritingStyle("en_US", "qwerty")

    @Before fun clear() {
        SettingsManager.getPreferences(context).edit().clear().commit()
    }

    @Test fun appLanguageSuggestsOnceAndPresetKeepsIndependentWritingChoice() {
        style.suggestForAppLanguage(context, "de")
        assertEquals(listOf("de"), style.languages(context))
        style.select(context, listOf("fr", "de"))
        style.suggestForAppLanguage(context, "en")
        SettingsManager.setAppLanguageTag(context, "it")
        val layout = SettingsManager.getKeyboardLayout(context)
        applyDevsChoiceSettings(context)
        assertEquals(listOf("fr", "de"), style.copy(locale = "en-US").languages(context))
        assertEquals("it", SettingsManager.getAppLanguageTag(context))
        assertEquals(layout, SettingsManager.getKeyboardLayout(context))
        assertEquals(listOf("en"), style.copy(layout = "qwertz").languages(context))
        SettingsManager.removeAdditionalSuggestionLocalesForInputStyle(context, "en-US", "qwerty")
        assertEquals(listOf("en"), style.languages(context))
    }

    @Test fun existingStylesAndUpdatesKeepExplicitSelections() {
        SettingsManager.setAdditionalSuggestionLocalesForInputStyle(context, "en", "qwerty", listOf("fr"))
        style.suggestForAppLanguage(context, "de")
        assertEquals(listOf("en", "fr"), style.languages(context))
        style.select(context, listOf("en"))
        assertEquals(listOf("en"), style.languages(context))
        assertEquals(listOf("en", "fr"), style.copy(locale = "en-GB").languages(context))
        clear()
        SettingsManager.setTutorialCompleted(context)
        style.suggestForAppLanguage(context, "de")
        assertEquals(listOf("en"), style.languages(context))
    }

    @Test fun activeLanguageSetOrdersModelsAndOldCatalogCannotHideSingles() {
        val pair = ModelRepositoryManager.offlineCatalog(context).items.first { it.id == "de_en" }
        val single = pair.copy(id = "de", languages = listOf("de"), url = pair.url.replace("/v3/", "/v4/"))
        val french = single.copy(id = "fr", languages = listOf("fr"))
        val catalog = listOf(pair, french, single)
        fun first(vararg preferred: String) =
            languagePacks(emptyList(), catalog, emptyList(), emptySet(), preferred.toList()).first().id
        assertEquals("de", first("de"))
        assertEquals("fr", first("fr", "de"))
        assertEquals("de_en", first("de", "en"))
        assertEquals("de_en", first("en", "de"))
        assertNull(freshModelCatalog(catalog, listOf(pair)))
        assertEquals(catalog, freshModelCatalog(listOf(pair), catalog))
    }
}
