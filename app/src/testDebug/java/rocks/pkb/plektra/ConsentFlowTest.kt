package rocks.pkb.plektra

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rocks.pkb.plektra.inputmethod.ClicksLauncherButtonAccessibilityService
import rocks.pkb.plektra.inputmethod.PermissionRequestActivity
import rocks.pkb.plektra.inputmethod.speech.SpeechProvider
import rocks.pkb.plektra.inputmethod.speech.SpeechSettings
import rocks.pkb.plektra.training.TypingTrainingConsent

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-rUS-w360dp-h600dp")
class ConsentFlowTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app = RuntimeEnvironment.getApplication()
    private fun row(title: Int) = compose.onNodeWithText(app.getString(title))
    private fun settings(id: String) = ActivityScenario.launch<SettingsActivity>(
        Intent(Intent.ACTION_VIEW, Uri.parse(SettingLinkRegistry.buildLink(id))).setClass(app, SettingsActivity::class.java)
    )

    @Test fun bluetoothOpensOnTapAndCanBeDeclinedWithoutOpeningAndroid() {
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        settings(SettingLinkIds.CLICKS_BLUETOOTH).use {
            row(R.string.clicks_bluetooth_permission_description).assertDoesNotExist()
            row(R.string.clicks_device_status_title).assertIsDisplayed().performClick()
            row(R.string.clicks_bluetooth_permission_description).assertIsDisplayed()
            row(R.string.clicks_bluetooth_permission_not_now).performClick()
            row(R.string.clicks_bluetooth_permission_description).assertDoesNotExist()
            compose.runOnIdle {
                assertFalse(hasClicksBluetoothPermission(app))
                assertNull(shadowOf(app).nextStartedActivity)
            }
        }
    }

    @Test fun overviewOpensFromAboutAndLinksBackToExistingControls() {
        settings(SettingLinkIds.ABOUT_PERMISSIONS).use {
            row(R.string.consent_overview).assertIsDisplayed().performClick()
            compose.waitForIdle()
            val child = requireNotNull(shadowOf(app).nextStartedActivity)
            ActivityScenario.launch<SettingsActivity>(child).use {
                row(R.string.consent_overview_summary).assertIsDisplayed()
                row(R.string.consent_mic).performScrollTo().performClick()
                compose.runOnIdle {
                    val link = requireNotNull(shadowOf(app).nextStartedActivity).data
                    assertEquals("speech.provider", link?.let(SettingLinkRegistry::parseSettingLinkUri))
                }
            }
        }
    }

    @Test fun overviewReflectsLocalDecisionsAndOnlyOffersExistingControls() {
        SpeechSettings.setProvider(app, SpeechProvider.OPENAI)
        val rows = permissionStatuses(app)
        rows.forEach { assertNotNull(it.target, SettingLinkRegistry.byId(it.target)) }
        assertEquals(BuildConfig.ENABLE_ACCESSIBILITY_SERVICE, rows.any { it.target == SettingLinkIds.LAUNCHER_FILTER })
        assertEquals(offersNotifications(app), rows.any { it.target == SettingLinkIds.NOTIFICATIONS })
        assertEquals(R.string.mac_command_status_off, rows.single { it.target == SettingLinkIds.OPENAI_AUDIO }.status)
        assertFalse(rows.any { it.target == SettingLinkIds.ROUTER_AUDIO })
        assertTrue(ConsentPurpose.OPENAI.setGranted(app, true))
        SpeechSettings.setProvider(app, SpeechProvider.OPENROUTER)
        val updated = permissionStatuses(app)
        assertEquals(R.string.consent_allowed, updated.single { it.target == SettingLinkIds.OPENAI_AUDIO }.status)
        assertEquals(R.string.mac_command_status_off, updated.single { it.target == SettingLinkIds.ROUTER_AUDIO }.status)
        assertTrue(ConsentPurpose.OPENAI.setGranted(app, false))
        val entry = requireNotNull(SettingLinkRegistry.byId(SettingLinkIds.OPENAI_AUDIO))
        assertEquals("speech.provider", SettingLinkRegistry.visibleTarget(app, entry).id)
        TypingTrainingConsent.give(app)
        assertTrue(ConsentPurpose.TRAINING.granted(app))
        assertTrue(ConsentPurpose.TRAINING.setGranted(app, false))
        assertFalse(TypingTrainingConsent.isGiven(app))
    }

    @Test fun enablingAndRevokingLauncherKeepsEditorAndDoesNotReopenAndroid() {
        if (!BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) return
        val component = ComponentName(app, ClicksLauncherButtonAccessibilityService::class.java)
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            component.flattenToString())
        assertTrue(ConsentPurpose.EDITING.setGranted(app, true))
        settings(SettingLinkIds.LAUNCHER_FILTER).use {
            row(R.string.consent_launcher_title).assertIsDisplayed().performClick()
            row(R.string.consent_allow).performClick()
            compose.runOnIdle {
                assertTrue(ConsentPurpose.LAUNCHER.granted(app))
                assertNull(shadowOf(app).nextStartedActivity)
            }
            row(R.string.consent_launcher_title).performClick()
            row(R.string.clicks_revoke).performClick()
            compose.runOnIdle {
                assertFalse(ConsentPurpose.LAUNCHER.granted(app))
                assertTrue(ConsentPurpose.EDITING.granted(app))
                assertFalse(ConsentPurpose.CLICKS.granted(app))
            }
        }
    }

    @Test fun microphonePermissionAloneNeverAllowsCloudAudio() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        SpeechSettings.setProvider(app, SpeechProvider.OPENAI)
        fun request() = ActivityScenario.launch<PermissionRequestActivity>(
            Intent(app, PermissionRequestActivity::class.java))
        request().use {
            row(R.string.consent_openai_body).assertIsDisplayed()
            row(R.string.clicks_decline).performClick()
            compose.runOnIdle { assertFalse(ConsentPurpose.OPENAI.granted(app)) }
        }
        request().use {
            row(R.string.consent_allow).performClick()
            compose.runOnIdle {
                assertTrue(ConsentPurpose.OPENAI.granted(app))
                assertFalse(ConsentPurpose.OPENROUTER.granted(app))
            }
        }
        assertNull(ConsentPurpose.forSpeech(SpeechProvider.FUTO))
        assertNull(ConsentPurpose.forSpeech(SpeechProvider.SYSTEM))
    }
}
