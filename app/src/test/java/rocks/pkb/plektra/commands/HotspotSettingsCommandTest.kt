package rocks.pkb.plektra.commands

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.commands.DeviceControlCommandSource.Companion.ACTION_TETHER_SETTINGS
import rocks.pkb.plektra.commands.DeviceControlCommandSource.Companion.COMMAND_ANDROID_HOTSPOT_SETTINGS

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HotspotSettingsCommandTest {

    private lateinit var context: Application
    private val tetherSettings = ComponentName("com.android.settings", "com.android.settings.Settings\$TetherSettingsActivity")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
    }

    @Test
    fun command_isHiddenWhenTetherSettingsDoNotResolve() {
        assertNull(hotspotOrNull())
    }

    @Test
    fun command_reachesNavModeAndQuickLauncher() {
        installTetherSettings()
        SettingsManager.setCommandSourceVisibility(
            context,
            CommandSourceId.entries.map { SettingsManager.CommandSourceVisibility(it.storageValue, quickLauncherEnabled = true) }
        )
        val registry = CommandRegistry(context)

        assertTrue(registry.getCommands(CommandSurface.NavMode).any { it.id == COMMAND_ANDROID_HOTSPOT_SETTINGS })
        assertTrue(registry.getCommands(CommandSurface.QuickLauncher).any { it.id == COMMAND_ANDROID_HOTSPOT_SETTINGS })
        assertTrue(registry.search(CommandSurface.QuickLauncher, "tethering").any { it.id == COMMAND_ANDROID_HOTSPOT_SETTINGS })
    }

    @Test
    fun command_saysItOpensSettings() {
        installTetherSettings()

        val command = hotspotOrNull()!!

        assertEquals("Open hotspot settings", command.label)
        assertEquals("Android settings", command.subtitle)
    }

    @Test
    @Config(qualifiers = "de")
    fun germanLabelAndSearchTermsAreUsed() {
        installTetherSettings()

        assertEquals("Hotspot-Einstellungen öffnen", hotspotOrNull()!!.label)
        assertTrue(
            CommandRegistry(context).search(CommandSurface.NavMode, "WLAN-Hotspot")
                .any { it.id == COMMAND_ANDROID_HOTSPOT_SETTINGS }
        )
    }

    @Test
    fun execute_opensAndroidTetherSettingsWithoutOemComponent() {
        installTetherSettings()

        val result = CommandExecutor(context, showToast = false).execute(hotspotOrNull()!!)

        assertTrue(result.isSuccess)
        val started = shadowOf(context).nextStartedActivity
        assertEquals(ACTION_TETHER_SETTINGS, started.action)
        assertNull(started.component)
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    private fun hotspotOrNull(): CommandTarget? {
        return DeviceControlCommandSource().getCommands(context).firstOrNull { it.id == COMMAND_ANDROID_HOTSPOT_SETTINGS }
    }

    private fun installTetherSettings() {
        install(tetherSettings, IntentFilter(ACTION_TETHER_SETTINGS).apply { addCategory(Intent.CATEGORY_DEFAULT) })
    }

    private fun install(component: ComponentName, filter: IntentFilter) {
        val packageManager = shadowOf(context.packageManager)
        packageManager.addOrUpdateActivity(
            ActivityInfo().apply {
                packageName = component.packageName
                name = component.className
                exported = true
                enabled = true
            }
        )
        packageManager.addIntentFilterForActivity(component, filter)
    }
}
