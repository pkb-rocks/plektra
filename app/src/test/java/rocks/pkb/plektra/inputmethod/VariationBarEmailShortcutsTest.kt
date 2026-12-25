package rocks.pkb.plektra.inputmethod

import android.app.Activity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.SettingLinkRegistry
import rocks.pkb.plektra.backup.BackupPreferenceContract
import rocks.pkb.plektra.inputmethod.ui.VariationBarView

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class VariationBarEmailShortcutsTest {
    private lateinit var activity: Activity
    private lateinit var bar: VariationBarView

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        SettingsManager.getPreferences(activity).edit().clear().commit()
        SettingsManager.getVariationsFile(activity).delete()
        bar = VariationBarView(activity, activity.assets)
    }

    private fun emailSnapshot(
        shift: Boolean = false,
        alt: Boolean = false
    ) = StatusBarController.StatusSnapshot(
        capsLockEnabled = false,
        shiftPhysicallyPressed = shift,
        ctrlPhysicallyPressed = false,
        altPhysicallyPressed = alt,
        shiftOneShot = false,
        ctrlLatchActive = false,
        ctrlLatchFromNavMode = false,
        altLatchActive = false,
        ctrlOneShot = false,
        altOneShot = false,
        symPage = 0,
        shouldDisableSuggestions = true,
        shouldDisableVariations = true,
        isEmailField = true
    )

    @Test
    fun emailShortcutsEnabledByDefaultShowsEmailVariationsInEmailFields() {
        assertTrue(SettingsManager.isEmailVariationsEnabled(activity))
        val resolved = bar.resolveStaticVariations(emailSnapshot())
        assertTrue("expected '@' in $resolved", "@" in resolved)
        assertTrue("expected '.com' in $resolved", ".com" in resolved)
    }

    @Test
    fun disablingEmailShortcutsKeepsStaticVariationLayersInEmailFields() {
        SettingsManager.setSuggestionsEnabled(activity, false)
        SettingsManager.setStaticVariationBarPreset(activity, SettingsManager.STATIC_VARIATION_PRESET_SYMBOLS)
        SettingsManager.setEmailVariationsEnabled(activity, false)
        assertFalse(SettingsManager.isEmailVariationsEnabled(activity))

        val base = bar.resolveStaticVariations(emailSnapshot())
        val shift = bar.resolveStaticVariations(emailSnapshot(shift = true))
        val alt = bar.resolveStaticVariations(emailSnapshot(alt = true))

        assertEquals(listOf("@", "\"", ":", "!", "?", ",", "."), base)
        assertEquals(listOf("{", "}", "€", "=", "~", ";", "¿"), shift)
        assertEquals(listOf("<", ">", "¥", "|", "`", "´", "°"), alt)
    }

    @Test
    fun emailShortcutsPreferenceIsExportableAndRegisteredInSettingLinks() {
        assertTrue(BackupPreferenceContract.isExportable("plektra_prefs", "email_variations_enabled"))
        assertNotNull(SettingLinkRegistry.byId("variations.email_shortcuts"))
    }
}
