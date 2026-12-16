package rocks.pkb.plektra

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-rUS-w320dp-h600dp")
class SupportAndRecorderTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun tutorialOffersUpdateNoticesOnlyOnRequestAndOnlyForGithubUpdates() {
        val app = compose.activity.application
        val permission = android.Manifest.permission.POST_NOTIFICATIONS
        shadowOf(app).denyPermissions(permission)
        val requests = mutableListOf<String>()
        SettingsManager.setUpdateReminderInterval(app, rocks.pkb.plektra.update.UpdateReminderInterval.ONCE)
        compose.setContent { MaterialTheme { NotificationPermissionRow(tutorial = true) { requests += it } } }
        val button = compose.onNodeWithText(app.getString(R.string.consent_update_notifications))
        compose.runOnIdle { assertTrue(requests.isEmpty()) }
        if (BuildConfig.ENABLE_GITHUB_UPDATE_CHECKS) {
            button.assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(listOf(permission), requests) }
        } else button.assertDoesNotExist()
    }

    @Test fun tutorialRespectsDisabledUpdateReminders() {
        val app = compose.activity.application
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        SettingsManager.setUpdateReminderInterval(app, rocks.pkb.plektra.update.UpdateReminderInterval.OFF)
        compose.setContent { MaterialTheme { NotificationPermissionRow(tutorial = true) } }
        compose.onNodeWithText(app.getString(R.string.consent_update_notifications)).assertDoesNotExist()
    }

    @Test fun changingDisplaysDoesNotRequestNotificationsAgainAfterDenial() {
        val restore = StateRestorationTester(compose)
        val requests = mutableListOf<String>()
        val permission = android.Manifest.permission.POST_NOTIFICATIONS
        val application = compose.activity.application
        val shadow = shadowOf(application)
        shadow.denyPermissions(permission)
        restore.setContent { MaterialTheme { NotificationPermissionRow { requests += it } } }
        compose.runOnIdle { assertTrue(requests.isEmpty()) }
        compose.onNodeWithText(application.getString(R.string.consent_notifications)).performClick()
        compose.runOnIdle { assertEquals(listOf(permission), requests) }
        repeat(2) {
            restore.emulateSavedInstanceStateRestore()
            compose.runOnIdle { assertEquals(listOf(permission), requests) }
        }
    }

    @Test fun eitherSupportLinkOpensOnlyOnTapAndNeverFinishesTheTutorial() {
        var tutorial by mutableStateOf(false)
        var finished = false
        compose.setContent {
            MaterialTheme {
                if (tutorial) TutorialReadyPageContent(onComplete = { finished = true })
                else HomeFooter()
            }
        }
        val app = shadowOf(compose.activity.application)
        repeat(2) { index ->
            compose.runOnIdle { tutorial = index == 1 }
            val link = compose.onNodeWithText(compose.activity.getString(R.string.about_support_project))
            if (index == 1) link.performScrollTo()
            link.assertIsDisplayed().assertHasClickAction()
            assertNull(app.nextStartedActivity)
            link.performClick()
            compose.runOnIdle {
                val opened = app.nextStartedActivity
                assertEquals(Intent.ACTION_VIEW, opened.action)
                assertEquals("https://pkb.rocks/donate", opened.dataString)
                assertNull(app.nextStartedActivity)
                assertFalse(finished)
            }
        }
    }

    @Test fun allFourRecorderActionsStayOnOneRowInNarrowWindowsWithLargeText() {
        var scale by mutableFloatStateOf(1f)
        val called = mutableListOf<Int>()
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                    Box(Modifier.width(268.dp)) {
                        RecorderActions(false, { called.add(0) }, { called.add(1) }, { called.add(2) }, { called.add(3) })
                    }
                }
            }
        }
        for (fontScale in listOf(1f, 1.65f)) {
            compose.runOnIdle { scale = fontScale }
            val bounds = listOf(R.string.debug_recorder_record, R.string.debug_recorder_clear,
                R.string.debug_recorder_view, R.string.debug_recorder_share).map { id ->
                val label = compose.activity.getString(id)
                compose.onNode(hasText(label) or hasContentDescription(label))
                    .assertIsDisplayed().assertHasClickAction().performClick().fetchSemanticsNode().boundsInRoot
            }
            assertEquals(1, bounds.map { it.top }.distinct().size)
            assertTrue(bounds.zipWithNext().all { (left, right) -> left.right <= right.left })
        }
        compose.runOnIdle { assertEquals(listOf(0, 1, 2, 3, 0, 1, 2, 3), called) }
    }

    @Test fun captionPreviewDoesNotChangeTheKeyboardSetting() {
        val context = compose.activity
        val before = SettingsManager.getImeCaptionBarChoice(context)
        compose.setContent { MaterialTheme { TutorialImeCaptionBarPageContent() } }
        for (label in listOf(R.string.preview_without_bar, R.string.preview_with_bar)) {
            compose.onNodeWithText(context.getString(label)).performScrollTo().performClick().assertIsSelected()
            compose.runOnIdle { assertEquals(before, SettingsManager.getImeCaptionBarChoice(context)) }
        }
    }
}
