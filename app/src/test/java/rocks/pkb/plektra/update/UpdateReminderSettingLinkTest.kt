package rocks.pkb.plektra.update

import android.content.Context
import org.junit.Assert.assertEquals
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

/** The update reminder setting: its link, its availability and its stored interval. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class UpdateReminderSettingLinkTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearSettings() {
        SettingsManager.getPreferences(context).edit().clear().commit()
    }

    @Test
    fun linkResolvesToTheAdvancedRowWhereGithubChecksRun() {
        val entry = requireNotNull(SettingLinkRegistry.byId("advanced.update_reminders"))

        assertEquals(SettingsDestination.Advanced, entry.route.destination)
        // Stable Debug checks GitHub itself unless installed from F-Droid.
        assertTrue(shouldUseGithubUpdateChecks(context))
        assertTrue(entry.isAvailable(context))
        assertEquals(entry, SettingLinkRegistry.visibleTarget(context, entry))
        assertTrue(SettingLinkRegistry.search(context, context.getString(entry.titleRes)).any { it.id == entry.id })
    }

    @Test
    fun intervalDefaultsToTheChannelAndPersists() {
        assertEquals(UpdateReminderInterval.defaultFor(BuildConfig.RELEASE_CHANNEL), SettingsManager.getUpdateReminderInterval(context))

        SettingsManager.setUpdateReminderInterval(context, UpdateReminderInterval.OFF)
        assertEquals(UpdateReminderInterval.OFF, SettingsManager.getUpdateReminderInterval(context))

        SettingsManager.setUpdateReminderLastNotified(context, "v26.12", 1234L)
        assertEquals("v26.12" to 1234L, SettingsManager.getUpdateReminderLastNotified(context))
    }
}
