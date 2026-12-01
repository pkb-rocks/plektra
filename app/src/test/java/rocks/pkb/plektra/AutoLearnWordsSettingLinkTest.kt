package rocks.pkb.plektra

import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import rocks.pkb.plektra.backup.PreferenceSchemas
import rocks.pkb.plektra.backup.PreferenceValueType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AutoLearnWordsSettingLinkTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val id = SettingLinkIds.AUTO_CORRECTION_AUTO_LEARN_WORDS

    @Before
    fun resetSettings() {
        SettingsManager.getPreferences(context).edit().clear().commit()
    }

    @Test
    fun entryIsRegisteredOnTheAutoCorrectionPageWithItsOwnLink() {
        assertEquals("auto_correction.auto_learn_words", id)
        val entry = requireNotNull(SettingLinkRegistry.byId(id))
        assertEquals(SettingsDestination.AutoCorrection, entry.route.destination)
        assertEquals(R.string.auto_correct_auto_learn_title, entry.titleRes)
        assertEquals(R.string.auto_correct_auto_learn_description, entry.summaryRes)
        assertEquals(id, SettingLinkRegistry.parseSettingLinkUri(Uri.parse("plektra://setting/$id")))
        assertEquals(id, SettingLinkRegistry.parseSettingLinkUri(Uri.parse(SettingLinkRegistry.buildLink(id))))
        assertTrue(SettingLinkRegistry.keywordsById.containsKey(id))
    }

    @Test
    fun linkResolvesToItsRowWhilePersonalizationIsOnAndToPersonalizationOtherwise() {
        val entry = requireNotNull(SettingLinkRegistry.byId(id))
        assertTrue(entry.isAvailable(context))
        assertEquals(id, SettingLinkRegistry.visibleTarget(context, entry).id)

        // Auto-learning off keeps the row reachable: the link is where the user turns it back on.
        SettingsManager.setSuggestionsAutoLearnThreshold(context, 0)
        assertEquals(id, SettingLinkRegistry.visibleTarget(context, entry).id)

        SettingsManager.setSuggestionsPersonalizationEnabled(context, false)
        assertEquals(
            SettingLinkIds.AUTO_CORRECTION_SUGGESTIONS_PERSONALIZATION,
            SettingLinkRegistry.visibleTarget(context, entry).id
        )
    }

    @Test
    fun settingsSearchFindsItInEnglishAndGerman() {
        for (query in listOf("learn unknown words", "auto learn", "new words", "personal dictionary")) {
            assertTrue(query, SettingLinkRegistry.search(context, query).any { it.id == id })
        }
        val german = context.createConfigurationContext(
            Configuration(context.resources.configuration).apply { setLocale(Locale.GERMAN) }
        )
        for (query in listOf("unbekannte Wörter", "automatisch lernen", "Benutzerwörterbuch")) {
            assertTrue(query, SettingLinkRegistry.search(german, query).any { it.id == id })
        }
    }

    @Test
    fun thresholdDefaultsToThreeAcceptsOffThreeFiveAndIsBackedUp() {
        assertEquals(3, SettingsManager.getSuggestionsAutoLearnThreshold(context))
        for (threshold in listOf(0, 5, 3)) {
            SettingsManager.setSuggestionsAutoLearnThreshold(context, threshold)
            assertEquals(threshold, SettingsManager.getSuggestionsAutoLearnThreshold(context))
        }
        SettingsManager.getPreferences(context).edit()
            .putInt(SettingsManager.KEY_SUGGESTIONS_AUTO_LEARN_THRESHOLD, 4)
            .commit()
        assertEquals(3, SettingsManager.getSuggestionsAutoLearnThreshold(context))
        assertEquals(
            PreferenceValueType.INT,
            PreferenceSchemas.expectedType("plektra_prefs", SettingsManager.KEY_SUGGESTIONS_AUTO_LEARN_THRESHOLD)
        )
    }
}
