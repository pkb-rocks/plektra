package rocks.pkb.plektra.training

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import rocks.pkb.plektra.BuildConfig
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.permissionStatuses
import rocks.pkb.plektra.TypingTrainingReminderSetting
import rocks.pkb.plektra.TypingTrainingWhatsNewCard

/**
 * Builds without `plektra.typingTrainingUploadUrl`: the weekly reminder, its What's new card and
 * sharing stay off, while sessions are still saved and exported. Each case also runs with an
 * upload server so that the assertions cannot pass for an unrelated reason.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TypingTrainingWithoutUploadServerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val sessionDir get() = File(context.filesDir, "typing-training")

    @get:Rule val activity = createAndroidComposeRule<TypingTrainingActivity>()

    @Before
    fun buildWithoutUploadServer() {
        TypingTrainingSharing.uploadUrl = ""
        TypingTrainingReminderPolicy.releaseChannel = "nightly"
    }

    @After
    fun restoreBuildGate() {
        TypingTrainingSharing.uploadUrl = BuildConfig.TYPING_TRAINING_UPLOAD_URL
        TypingTrainingReminderPolicy.releaseChannel = BuildConfig.RELEASE_CHANNEL
        sessionDir.deleteRecursively()
    }

    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)

    private fun shown(value: String) = activity.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun earlierSharingPermissionRemainsRevocableWithoutServerOrSavedSessions() {
        TypingTrainingConsent.give(context)
        activity.activityRule.scenario.recreate()
        assertTrue(permissionStatuses(context).any { it.title == R.string.consent_training })
        activity.onNodeWithText(text(R.string.consent_training_manage)).performScrollTo().performClick()
        activity.onNodeWithText(text(R.string.clicks_revoke)).performClick()
        activity.waitForIdle()
        assertFalse(TypingTrainingConsent.isGiven(context))
        assertFalse(permissionStatuses(context).any { it.title == R.string.consent_training })
        activity.onNodeWithText(text(R.string.consent_training_manage)).assertDoesNotExist()
    }

    @Test
    fun withoutUploadServerSessionsAreSavedAndExportedButNotShared() {
        recordSession("hello world ")

        val files = sessionDir.listFiles { file -> file.name.startsWith("session-") }.orEmpty()
        assertEquals(1, files.size)
        assertTrue(files.single().readText().contains("\"typedText\":\"hello world \""))

        activity.waitUntil(timeoutMillis = 5_000) { shown(text(R.string.typing_training_share_all, 1)) }
        activity.onNodeWithText(text(R.string.typing_training_share_all, 1)).performScrollTo().assertIsNotEnabled()
        activity.onNodeWithText(text(R.string.typing_training_share_not_configured)).assertExists()

        activity.onNodeWithContentDescription(text(R.string.typing_training_export)).performScrollTo().performClick()
        waitForToast()
        assertEquals(
            text(R.string.typing_training_exported, "Download/Plektra typing training"),
            ShadowToast.getTextOfLatestToast()
        )
    }

    @Test
    fun withUploadServerTheSavedSessionCanBeShared() {
        TypingTrainingSharing.uploadUrl = "https://datadrop.example"
        recordSession("hello world ")

        activity.waitUntil(timeoutMillis = 5_000) { shown(text(R.string.typing_training_share_all, 1)) }
        activity.onNodeWithText(text(R.string.typing_training_share_all, 1)).performScrollTo().assertIsEnabled()
        assertFalse(shown(text(R.string.typing_training_share_not_configured)))
    }

    private fun recordSession(typed: String) {
        activity.onNodeWithText(text(R.string.typing_training_start)).performScrollTo().performClick()
        activity.waitForIdle()
        val field = requireNotNull(findEditText(activity.activity.window.decorView)) { "No training field" }
        activity.runOnUiThread { field.append(typed) }
        activity.onNodeWithText(text(R.string.typing_training_stop)).performClick()
        activity.waitUntil(timeoutMillis = 5_000) {
            sessionDir.listFiles { file -> file.name.startsWith("session-") }.orEmpty().isNotEmpty()
        }
    }

    /** The export runs on Dispatchers.IO; its toast is posted back to the paused main looper. */
    private fun waitForToast() {
        val deadline = System.currentTimeMillis() + 5_000
        while (ShadowToast.shownToastCount() == 0 && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
    }

    private fun findEditText(view: View): EditText? = when (view) {
        is EditText -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findEditText(view.getChildAt(it)) }
        else -> null
    }
}

/** The reminder switch and What's new card follow the same build gate. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TypingTrainingReminderSurfacesTest {
    @get:Rule val compose = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun clearState() {
        SettingsManager.getPreferences(context).edit().clear().commit()
        TypingTrainingSharing.sharedLog(context).delete()
    }

    @After
    fun restoreBuildGate() {
        TypingTrainingSharing.uploadUrl = BuildConfig.TYPING_TRAINING_UPLOAD_URL
        TypingTrainingReminderPolicy.releaseChannel = BuildConfig.RELEASE_CHANNEL
        TypingTrainingSharing.sharedLog(context).delete()
    }

    private fun shown(id: Int) = compose.onAllNodesWithText(context.getString(id)).fetchSemanticsNodes().isNotEmpty()

    private fun showSurfaces(uploadUrl: String) {
        TypingTrainingReminderPolicy.releaseChannel = "nightly"
        TypingTrainingSharing.uploadUrl = uploadUrl
        compose.setContent {
            Column {
                TypingTrainingWhatsNewCard()
                TypingTrainingReminderSetting()
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun nightlyWithoutUploadServerShowsNoReminderOrWhatsNewCard() {
        showSurfaces(uploadUrl = "")

        assertFalse(shown(R.string.typing_training_whats_new_title))
        assertFalse(shown(R.string.typing_training_reminder_setting_title))
    }

    @Test
    fun nightlyWithUploadServerShowsReminderAndWhatsNewCard() {
        showSurfaces(uploadUrl = "https://datadrop.example")

        assertTrue(shown(R.string.typing_training_whats_new_title))
        assertTrue(shown(R.string.typing_training_reminder_setting_description))
        // The next What's new page leaves the card out.
        assertTrue(SettingsManager.getTypingTrainingWhatsNewShown(context))
    }

    @Test
    fun whatsNewCardShownBeforeStaysAway() {
        SettingsManager.setTypingTrainingWhatsNewShown(context)
        showSurfaces(uploadUrl = "https://datadrop.example")

        assertFalse(shown(R.string.typing_training_whats_new_title))
        assertTrue(shown(R.string.typing_training_reminder_setting_description))
    }

    @Test
    fun whatsNewCardStaysAwayOnceTheReminderIsOff() {
        SettingsManager.setTypingTrainingReminderEnabled(context, false)
        showSurfaces(uploadUrl = "https://datadrop.example")

        assertFalse(shown(R.string.typing_training_whats_new_title))
        assertFalse(SettingsManager.getTypingTrainingWhatsNewShown(context))
    }

    @Test
    fun whatsNewCardStaysAwayAfterSharing() {
        TypingTrainingSharing.sharedLog(context).apply { parentFile?.mkdirs(); writeText("${"a".repeat(64)}\n") }
        showSurfaces(uploadUrl = "https://datadrop.example")

        assertFalse(shown(R.string.typing_training_whats_new_title))
    }
}
