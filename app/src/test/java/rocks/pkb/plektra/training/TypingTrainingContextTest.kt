package rocks.pkb.plektra.training

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import rocks.pkb.plektra.backup.BackupPreferenceContract

class TypingTrainingContextTest {

    @Test
    fun sharedSettingsLeaveOutPersonalContentAndUnknownKeys() {
        val settings = TypingTrainingContext.shareableSettings(
            mapOf(
                "keyboard_layout" to "qwertz",
                "bounce_keys_enabled" to true,
                "auto_correct_enabled_languages" to setOf("en", "de"),
                "snippets_enabled" to true,
                "snippets_v1" to """[{"trigger":"addr","text":"Hauptstraße 1"}]""",
                "user_dictionary_entries" to "Zauner",
                "launcher_shortcuts" to "com.example.bank",
                "app_raw_mode_packages" to setOf("com.example.chat"),
                "auto_correct_custom_de" to """{"teh":"the"}""",
                "clicks_red_button_binding_output" to "private text",
                // Installed apps, accessory identity and per-device calibration state
                "keyboard_bar_hidden_apps" to setOf("com.example.bank"),
                "clicks_power_keyboard_snapshots_v1" to """[{"name":"Clicks Power","serial":"CP-0042"}]""",
                "clicks_power_soc_calibration_AA:BB:CC:DD:EE:FF" to "0.93"
            )
        )

        assertEquals(
            mapOf(
                "auto_correct_enabled_languages" to "[de, en]",
                "bounce_keys_enabled" to "true",
                "keyboard_layout" to "qwertz"
            ),
            settings
        )
    }

    @Test
    fun unknownKeysAreExcludedByDefault() {
        val unknown = mapOf(
            "some_future_key" to "anything",
            "keyboard_layout_custom_name" to "Grandma's layout",
            "software_keyboard_key_correction_profiles_backup" to "{}"
        )

        assertTrue(TypingTrainingContext.shareableSettings(unknown).isEmpty())
    }

    @Test
    fun everyListedSettingIsARegisteredPlektraPreference() {
        TypingTrainingContext.calibrationSettingKeys.forEach { key ->
            assertTrue("$key is not a registered plektra_prefs key", BackupPreferenceContract.isExportable("plektra_prefs", key))
        }
    }
}
