package rocks.pkb.plektra

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import rocks.pkb.plektra.dictionaries.InstalledDictionariesActivity

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SettingLinkNavigationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun link(url: String) = Intent(Intent.ACTION_VIEW, Uri.parse(url))

    @Test
    fun trainingWebLinkAndSearchLeaveTrackpadAndHighlightTheSameRow() {
        val intent = link("https://pkb.rocks/settings/advanced.typing_training")
        val trackpad = requireNotNull(SettingLinkRegistry.byId("trackpad.provider"))
        intent.putSettingChildren(trackpad.route)
        val training = requireNotNull(SettingLinkRegistry.byId("advanced.typing_training"))
        assertFalse(intent.matchesSettingChildren(training.route))
        assertEquals(training, intent.prepareSettingLink(context))
        assertTrue(intent.matchesSettingChildren(training.route))
        assertFalse(intent.matchesSettingChildren(trackpad.route))
        assertEquals(SettingsPage(SettingsDestination.Advanced), intent.settingsPage())
        assertNull(training.externalSettingIntent(context))
        assertTrue(SettingLinkRegistry.search(context, "training").contains(training))
    }

    @Test
    fun savedBackupLinksShareOneCanonicalExportRow() {
        val export = requireNotNull(SettingLinkRegistry.byId("backup.export"))
        for (url in listOf("https://pkb.rocks/settings/advanced.backup", "plektra://setting/advanced.backup",
            "https://pkb.rocks/settings/backup.export")) {
            assertEquals(export, link(url).prepareSettingLink(context))
        }
        assertEquals("https://pkb.rocks/settings/backup.export", SettingLinkRegistry.buildLink("advanced.backup"))
        assertTrue(SettingLinkRegistry.search(context, "advanced.backup").contains(export))
        assertEquals(1, SettingLinkRegistry.entries.count { it.titleRes == R.string.backup_now })
    }

    @Test
    fun savedExternalKeyboardLinksResolveToTheSameControlsAsSearch() {
        val links = listOf(
            "custom_input_styles.keyboard_mode_test" to SettingLinkIds.EXTERNAL_KEYBOARD_TEST,
            "custom_input_styles.mac_shortcuts" to SettingLinkIds.MAC_SHORTCUTS,
            "external_keyboards.native_mac_apps" to SettingLinkIds.NATIVE_MAC_APPS,
            "external_keyboards.layout_shortcuts" to SettingLinkIds.EXTERNAL_LAYOUT_SHORTCUTS,
            "custom_input_styles.mac_command_access" to SettingLinkIds.MAC_COMMAND_ACCESS
        )
        for ((savedId, target) in links) {
            for (url in listOf("https://pkb.rocks/settings/$savedId", "plektra://setting/$savedId")) {
                val intent = link(url)
                val entry = intent.prepareSettingLink(context)
                if (target == SettingLinkIds.MAC_COMMAND_ACCESS && !BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) {
                    assertNull(entry)
                    continue
                }
                val expected = requireNotNull(SettingLinkRegistry.byId(target))
                assertEquals(expected, entry)
                assertEquals(expected.route.toSettingsPage(), intent.settingsPage())
                assertTrue(intent.matchesSettingChildren(expected.route))
            }
        }
    }

    @Test
    fun nestedLinksSetTheSameChildExtrasAsManualNavigation() {
        val sensitivity = link("plektra://setting/trackpad.delete_swipe_threshold")
        val target = requireNotNull(sensitivity.prepareSettingLink(context))
        assertEquals("TrackpadGestures", sensitivity.getStringExtra("settings.child.advanced"))
        assertEquals("sensitivity", sensitivity.getStringExtra("settings.child.trackpad"))
        assertTrue(sensitivity.matchesSettingChildren(target.route))
        assertFalse(sensitivity.matchesSettingChildren(requireNotNull(SettingLinkRegistry.byId("trackpad.provider")).route))

        val expansion = link("https://pkb.rocks/settings/text_expansion.snippets.manage")
        val manageRow = requireNotNull(expansion.prepareSettingLink(context))
        assertEquals("expansion", expansion.getStringExtra("settings.child.text"))
        assertTrue(expansion.matchesSettingChildren(manageRow.route))
        expansion.putExtra("settings.child.snippets", "manage")
        assertFalse(expansion.matchesSettingChildren(manageRow.route))
    }

    @Test
    fun modelWebLinkFinishesTheDispatcherSoBackReturnsToTheCaller() {
        val link = link("https://pkb.rocks/settings/language.models")
            .setClass(context, SettingsActivity::class.java)
        val controller = Robolectric.buildActivity(SettingsActivity::class.java, link).create()
        try {
            val activity = controller.get()
            val started = requireNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(InstalledDictionariesActivity::class.java.name, started.component?.className)
            assertTrue(started.getBooleanExtra(InstalledDictionariesActivity.EXTRA_SHOW_MODELS, false))
            assertTrue(activity.isFinishing)
            assertNull(shadowOf(activity).nextStartedActivity)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun modelSearchAndBothSchemesSelectTheModelsTab() {
        val models = requireNotNull(SettingLinkRegistry.byId("language.models"))
        assertTrue(models.isAvailable(context))
        assertTrue(SettingLinkRegistry.search(context, context.getString(models.titleRes)).contains(models))
        for (url in listOf("https://pkb.rocks/settings/language.models", "plektra://setting/language.models")) {
            val entry = requireNotNull(link(url).prepareSettingLink(context))
            assertEquals(models, entry)
            val intent = requireNotNull(entry.externalSettingIntent(context))
            assertEquals(InstalledDictionariesActivity::class.java.name, intent.component?.className)
            assertTrue(intent.getBooleanExtra(InstalledDictionariesActivity.EXTRA_SHOW_MODELS, false))
            assertEquals(0, intent.flags)
        }
    }
}
