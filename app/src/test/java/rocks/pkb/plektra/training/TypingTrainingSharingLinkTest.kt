package rocks.pkb.plektra.training

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import rocks.pkb.plektra.BuildConfig
import rocks.pkb.plektra.SettingLinkRegistry
import rocks.pkb.plektra.SettingsDestination
import rocks.pkb.plektra.SettingsManager

/** Typing-training settings links and the build gate for sharing and its reminder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TypingTrainingSharingLinkTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearSettings() {
        SettingsManager.getPreferences(context).edit().clear().commit()
    }

    @After
    fun restoreBuildGate() {
        TypingTrainingSharing.uploadUrl = BuildConfig.TYPING_TRAINING_UPLOAD_URL
        TypingTrainingReminderPolicy.releaseChannel = BuildConfig.RELEASE_CHANNEL
    }

    @Test
    fun reminderNeedsANightlyBuildWithUploadServer() {
        assertTrue(TypingTrainingReminderPolicy.isAvailable("nightly", sharingConfigured = true))
        assertFalse(TypingTrainingReminderPolicy.isAvailable("nightly", sharingConfigured = false))
        assertFalse(TypingTrainingReminderPolicy.isAvailable("stable", sharingConfigured = true))

        TypingTrainingReminderPolicy.releaseChannel = "nightly"
        TypingTrainingSharing.uploadUrl = ""
        assertFalse(TypingTrainingSharing.isConfigured)
        assertFalse(TypingTrainingReminderPolicy.isAvailable())
        TypingTrainingSharing.uploadUrl = "https://datadrop.example"
        assertTrue(TypingTrainingSharing.isConfigured)
        assertTrue(TypingTrainingReminderPolicy.isAvailable())
    }

    @Test
    fun trainingAndCalibrationLinksResolveToTheirAdvancedRows() {
        TypingTrainingSharing.uploadUrl = ""
        listOf("advanced.typing_training", "advanced.key_correction").forEach { id ->
            val entry = requireNotNull(SettingLinkRegistry.byId(id)) { "$id is not registered" }
            assertTrue(entry.isAvailable(context))
            assertEquals(SettingsDestination.Advanced, entry.route.destination)
            assertEquals(entry, SettingLinkRegistry.visibleTarget(context, entry))
            assertTrue(
                "Search does not expose $id",
                SettingLinkRegistry.search(context, context.getString(entry.titleRes)).any { it.id == id }
            )
        }
        val toggle = requireNotNull(SettingLinkRegistry.byId("on_screen.key_correction"))
        assertTrue(toggle.isAvailable(context))
        assertEquals(toggle, SettingLinkRegistry.visibleTarget(context, toggle))
    }

    @Test
    fun withoutUploadServerTheReminderLinkFallsBackToTypingTraining() {
        TypingTrainingReminderPolicy.releaseChannel = "nightly"
        TypingTrainingSharing.uploadUrl = ""
        val reminder = requireNotNull(SettingLinkRegistry.byId("advanced.typing_training_reminder"))

        assertFalse(reminder.isAvailable(context))
        assertEquals("advanced.typing_training", SettingLinkRegistry.visibleTarget(context, reminder).id)
        assertFalse(
            SettingLinkRegistry.search(context, context.getString(reminder.titleRes)).any { it.id == reminder.id }
        )

        TypingTrainingSharing.uploadUrl = "https://datadrop.example"
        assertTrue(reminder.isAvailable(context))
        assertEquals(reminder, SettingLinkRegistry.visibleTarget(context, reminder))
    }
}
