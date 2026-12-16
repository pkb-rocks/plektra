package rocks.pkb.plektra.training

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.backup.BackupPreferenceContract

/** Sharing consent lives in a per-device file outside plektra_prefs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TypingTrainingConsentTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val local get() = context.getSharedPreferences(TypingTrainingConsent.PREFERENCES, Context.MODE_PRIVATE)

    @Before
    fun clear() {
        SettingsManager.getPreferences(context).edit().clear().commit()
        local.edit().clear().commit()
    }

    @Test
    fun withdrawingStopsEveryActiveBatchEvenAfterGrantingAgain() {
        assertTrue(TypingTrainingConsent.beginSharing(context) == null)
        TypingTrainingConsent.give(context)
        val batches = List(2) { requireNotNull(TypingTrainingConsent.beginSharing(context)) }
        try {
            TypingTrainingConsent.setGiven(context, false)
            TypingTrainingConsent.give(context)
            assertTrue(batches.all { it.cancelled })
        } finally {
            batches.forEach(TypingTrainingConsent::endSharing)
        }
    }

    @Test
    fun consentIsStoredOutsideTheBackedUpSettings() {
        assertFalse(TypingTrainingConsent.isGiven(context))

        TypingTrainingConsent.give(context)

        assertTrue(TypingTrainingConsent.isGiven(context))
        assertFalse(SettingsManager.getPreferences(context).all.keys.any { it.contains("consent") })
        assertFalse(BackupPreferenceContract.shouldExportPreferenceFile(TypingTrainingConsent.PREFERENCES))
    }

    @Test
    fun legacyValueIsRemovedWithoutCountingAsConsent() {
        listOf(true, false).forEach { legacyValue ->
            SettingsManager.getPreferences(context).edit().putBoolean(TypingTrainingConsent.LEGACY_KEY, legacyValue).commit()

            assertFalse(TypingTrainingConsent.isGiven(context))
            assertFalse(SettingsManager.getPreferences(context).contains(TypingTrainingConsent.LEGACY_KEY))
        }
    }

    @Test
    fun legacyValueDoesNotOverrideConsentGivenHere() {
        TypingTrainingConsent.give(context)
        SettingsManager.getPreferences(context).edit().putBoolean(TypingTrainingConsent.LEGACY_KEY, false).commit()

        assertTrue(TypingTrainingConsent.isGiven(context))
        assertFalse(SettingsManager.getPreferences(context).contains(TypingTrainingConsent.LEGACY_KEY))
    }
}
