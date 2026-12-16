package rocks.pkb.plektra

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h600dp")
class KeyboardShortcutSettingsTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app = RuntimeEnvironment.getApplication()

    private fun intent(id: String) = Intent(Intent.ACTION_VIEW, Uri.parse(SettingLinkRegistry.buildLink(id)))
        .setClass(app, SettingsActivity::class.java)

    private fun row(title: Int) = compose.onNodeWithText(app.getString(title))

    private fun ActivityScenario<SettingsActivity>.deliver(id: String) {
        onActivity {
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, intent(id))
        }
        compose.waitForIdle()
    }

    @Test fun externalKeyboardLinksRevealTheRightControlWithoutEnablingFiltering() {
        val layout = SettingsManager.getKeyboardLayout(app)
        val previous = SettingsManager.macShortcutsEnabled(app)
        ActivityScenario.launch<SettingsActivity>(intent(SettingLinkIds.EXTERNAL_KEYBOARD_TEST)).use { page ->
            row(R.string.mac_test_title).assertIsDisplayed()
            page.deliver(SettingLinkIds.MAC_SHORTCUTS)
            row(R.string.mac_shortcuts_title).assertIsDisplayed().performClick()
            compose.runOnIdle {
                assertEquals(!previous, SettingsManager.macShortcutsEnabled(app))
                assertEquals(layout, SettingsManager.getKeyboardLayout(app))
                assertFalse(MacAccessibilityConsent.granted(app))
                assertFalse(ClicksAccessibilityConsent.granted(app))
            }
            if (BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) {
                page.deliver(SettingLinkIds.MAC_COMMAND_ACCESS)
                row(R.string.mac_command_title).assertIsDisplayed().performClick()
                row(R.string.clicks_decline).assertIsDisplayed().performClick()
                row(R.string.clicks_decline).assertDoesNotExist()
                compose.runOnIdle {
                    assertFalse(MacAccessibilityConsent.granted(app))
                    assertFalse(ClicksAccessibilityConsent.granted(app))
                    assertNull(shadowOf(app).nextStartedActivity)
                }
            } else row(R.string.mac_command_title).assertDoesNotExist()
        }
    }

    @Test fun externalLayoutShortcutsAndNativeMacAppsLinksWorkIndependently() {
        val navLayoutAware = SettingsManager.getLayoutAwareCtrlShortcutsEnabled(app)
        val previousMacShortcuts = SettingsManager.macShortcutsEnabled(app)
        SettingsManager.setExternalLayoutShortcutsEnabled(app, false)
        SettingsManager.setNativeMacApps(app, emptySet())
        try {
            var childIntent: Intent? = null
            ActivityScenario.launch<SettingsActivity>(intent(SettingLinkIds.EXTERNAL_LAYOUT_SHORTCUTS)).use { page ->
                row(R.string.external_layout_shortcuts_title).assertIsDisplayed().performClick()
                compose.runOnIdle {
                    assertTrue(SettingsManager.externalLayoutShortcutsEnabled(app))
                    assertEquals(navLayoutAware, SettingsManager.getLayoutAwareCtrlShortcutsEnabled(app))
                    assertEquals(previousMacShortcuts, SettingsManager.macShortcutsEnabled(app))
                    assertFalse(MacAccessibilityConsent.granted(app))
                    assertFalse(ClicksAccessibilityConsent.granted(app))
                }

                page.deliver(SettingLinkIds.NATIVE_MAC_APPS)
                row(R.string.native_mac_apps_title).assertIsDisplayed().performClick()
                childIntent = compose.runOnIdle {
                    requireNotNull(shadowOf(app).nextStartedActivity)
                }
            }

            val appsPageIntent = requireNotNull(childIntent)
            assertEquals("native_mac_apps", appsPageIntent.getStringExtra("settings.child.external_keyboard"))

            SettingsManager.setNativeMacApps(app, setOf("org.deltos.app"))
            ActivityScenario.launch<SettingsActivity>(appsPageIntent).use {
                row(R.string.native_mac_apps_description).assertIsDisplayed()
                compose.onNodeWithContentDescription(app.getString(R.string.app_enter_behaviour_remove_app))
                    .assertIsDisplayed()
                    .performClick()
                compose.runOnIdle {
                    assertTrue(SettingsManager.nativeMacApps(app).isEmpty())
                }
                row(R.string.app_enter_behaviour_add_app).assertIsDisplayed().performClick()
                row(R.string.app_picker_title).assertIsDisplayed()
                row(R.string.app_picker_search_placeholder).assertIsDisplayed()
            }
        } finally {
            SettingsManager.setExternalLayoutShortcutsEnabled(app, false)
            SettingsManager.setNativeMacApps(app, emptySet())
        }
    }

    @Test fun launcherLinksScrollToEachControlAndFilterLinkUsesTheRegisteredTarget() {
        SettingsManager.setQuickLauncherMetaShortcuts(app, true)
        ActivityScenario.launch<SettingsActivity>(intent(SettingLinkIds.QUICK_LAUNCHER_META_SHORTCUTS)).use { page ->
            row(R.string.quick_launcher_meta_shortcuts_title).assertIsDisplayed()
            page.deliver(SettingLinkIds.QUICK_LAUNCHER_META_IN_TEXT_FIELDS)
            compose.onNode(hasText(app.getString(R.string.quick_launcher_meta_in_text_fields_description)))
                .assertIsDisplayed()
            page.deliver(SettingLinkIds.QUICK_LAUNCHER_META_SPACE)
            row(R.string.quick_launcher_meta_space_title).assertIsDisplayed().performClick()
            page.deliver(SettingLinkIds.QUICK_LAUNCHER_META_TAP)
            row(R.string.quick_launcher_meta_tap_title).assertIsDisplayed().performClick()
            compose.runOnIdle {
                assertFalse(SettingsManager.getQuickLauncherMetaSpace(app))
                assertTrue(SettingsManager.getQuickLauncherMetaTap(app))
                assertFalse(SettingsManager.macShortcutsEnabled(app))
            }
            if (BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) {
                row(R.string.consent_launcher_title).performScrollTo().performClick()
                compose.runOnIdle {
                    val link = requireNotNull(shadowOf(app).nextStartedActivity).data
                    assertEquals(SettingLinkIds.LAUNCHER_FILTER, link?.let(SettingLinkRegistry::parseSettingLinkUri))
                }
            } else row(R.string.consent_launcher_title).assertDoesNotExist()
        }
    }
}
