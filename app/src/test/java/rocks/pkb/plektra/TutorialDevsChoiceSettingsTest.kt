package rocks.pkb.plektra

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import rocks.pkb.plektra.inputmethod.AutoCorrector

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TutorialDevsChoiceSettingsTest {

    @Before
    fun setUp() {
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("plektra_prefs", android.content.Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun applyDevsChoiceSettings_setsVariationsLongPressAt200Ms() {
        val context = RuntimeEnvironment.getApplication()

        applyDevsChoiceSettings(context)

        assertEquals("variations", SettingsManager.getLongPressModifier(context))
        assertEquals(200L, SettingsManager.getLongPressThreshold(context))
    }

    @Test
    fun applyDevsChoiceSettings_enablesGermanAndEnglishSuggestionsWithoutEnglishDefaultReplacements() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("en", "de", "x-plektra"))

        applyDevsChoiceSettings(context)
        AutoCorrector.loadCorrections(context.assets, context)

        assertEquals("qwertz", SettingsManager.getKeyboardLayout(context))
        assertEquals(listOf("qwertz"), SettingsManager.getKeyboardLayoutList(context))
        assertTrue(SettingsManager.isExperimentalSuggestionsEnabled(context))
        assertTrue(SettingsManager.getSuggestionsEnabled(context))
        assertEquals(
            listOf("en"),
            SettingsManager.getAdditionalSuggestionLocalesForInputStyle(context, "de_DE", "qwertz")
        )
        assertEquals(
            listOf("de"),
            SettingsManager.getAdditionalSuggestionLocalesForInputStyle(context, "en_US", "qwertz")
        )
        val enabledReplacementLanguages = SettingsManager.getAutoCorrectEnabledLanguages(context)
        assertFalse(enabledReplacementLanguages.contains("en"))
        assertTrue(enabledReplacementLanguages.contains("de"))
        assertNull(AutoCorrector.processText("im ", locale = "de", context = context))
        assertNull(AutoCorrector.processText("im ", locale = "en", context = context))
    }

    @Test
    fun applyDevsChoiceSettings_preservesCustomRuleSetsAndOtherLanguageRulesWhileDisablingEnglishDefaults() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.saveCustomAutoCorrections(context, "work", mapOf("kdnr" to "KD-42"), "Work")
        SettingsManager.saveCustomAutoCorrections(context, "fr", mapOf("svp" to "s'il vous plaît"))
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("en", "de", "fr", "work", "x-plektra"))

        applyDevsChoiceSettings(context)
        AutoCorrector.loadCorrections(context.assets, context)

        val enabledAfterExplicit = SettingsManager.getAutoCorrectEnabledLanguages(context)
        assertFalse(enabledAfterExplicit.contains("en"))
        assertTrue(enabledAfterExplicit.contains("de"))
        assertTrue(enabledAfterExplicit.contains("x-plektra"))
        assertTrue(enabledAfterExplicit.contains("work"))
        assertTrue(enabledAfterExplicit.contains("fr"))
        assertEquals("KD-42", AutoCorrector.processText("kdnr ", locale = "de", context = context)?.second)
        assertEquals("s'il vous plaît", AutoCorrector.processText("svp ", locale = "de", context = context)?.second)
        assertNull(AutoCorrector.processText("im ", locale = "en", context = context))

        // Also preserve custom rule sets and custom rules in other languages when no explicit list existed.
        SettingsManager.getPreferences(context).edit().clear().commit()
        SettingsManager.saveCustomAutoCorrections(context, "work", mapOf("kdnr" to "KD-42"), "Work")
        SettingsManager.saveCustomAutoCorrections(context, "fr", mapOf("svp" to "s'il vous plaît"))

        applyDevsChoiceSettings(context)
        AutoCorrector.loadCorrections(context.assets, context)

        val enabledAfterDefault = SettingsManager.getAutoCorrectEnabledLanguages(context)
        assertFalse(enabledAfterDefault.contains("en"))
        assertTrue(enabledAfterDefault.contains("de"))
        assertTrue(enabledAfterDefault.contains("x-plektra"))
        assertTrue(enabledAfterDefault.contains("work"))
        assertTrue(enabledAfterDefault.contains("fr"))
        assertEquals("KD-42", AutoCorrector.processText("kdnr ", locale = "de", context = context)?.second)
        assertEquals("s'il vous plaît", AutoCorrector.processText("svp ", locale = "de", context = context)?.second)
        assertNull(AutoCorrector.processText("im ", locale = "en", context = context))
    }

    @Test
    fun applyDevsChoiceSettings_ignoresUnchangedBundledCopiesAndUnrelatedSystemLocaleExtras() {
        val context = RuntimeEnvironment.getApplication()
        // Simulate AutoCorrectEditScreen saving unchanged bundled Italian defaults.
        SettingsManager.saveCustomAutoCorrections(context, "it", mapOf("perche" to "perché", "cosi" to "così"))
        SettingsManager.setAdditionalSuggestionLocalesForInputStyle(context, "fr-FR", "qwertz", listOf("es"))

        val appConfig = context.applicationContext.resources.configuration
        val originalLocales = appConfig.locales
        try {
            appConfig.setLocale(java.util.Locale.FRANCE)
            applyDevsChoiceSettings(context)
        } finally {
            appConfig.setLocales(originalLocales)
        }

        val enabled = SettingsManager.getAutoCorrectEnabledLanguages(context)
        assertFalse(
            "Standard language with only unchanged bundled copies must not be enabled globally",
            enabled.contains("it")
        )
        assertFalse(enabled.contains("en"))
        assertTrue(enabled.contains("de"))
        assertTrue(enabled.contains("x-plektra"))
        assertEquals(
            "Unrelated system locale suggestion extras must not be deleted",
            listOf("es"),
            SettingsManager.getAdditionalSuggestionLocalesForInputStyle(context, "fr-FR", "qwertz")
        )
    }
}
