package rocks.pkb.plektra.training

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import rocks.pkb.plektra.backup.BackupPreferenceContract
import rocks.pkb.plektra.inputmethod.aospkeyboard.TraceDevicePrivacy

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
    fun keyboardsAreSharedWithoutDescriptorAndExternalNames() {
        val numbers = TypingTrainingContextTimeline()
        fun values(name: String, external: Boolean, descriptor: String, id: Int) = TypingTrainingContext.inputDeviceValues(
            TrainingInputDevice(id, descriptor, name, vendorId = 76, productId = 615, keyboardType = 2, sources = 0x101, external = external, virtual = false),
            numbers::deviceNumber
        )

        val builtIn = values("aw9523-key", external = false, descriptor = "f00dfeed0001", id = 3)
        val external = values("Anna's Magic Keyboard", external = true, descriptor = "c0ffee000002", id = 9)

        assertEquals("aw9523-key", builtIn["name"])
        assertEquals("1", builtIn["deviceNumber"])
        assertFalse("name" in external)
        assertEquals("2", external["deviceNumber"])
        assertEquals("76", external["vendorId"])
        listOf(builtIn, external).forEach { device ->
            assertFalse("descriptor" in device)
            assertTrue(device.values.none { it.contains("f00dfeed") || it.contains("c0ffee") })
        }
        // The end-of-session capture reuses the numbers of the session.
        assertEquals("2", values("Anna's Magic Keyboard", external = true, descriptor = "c0ffee000002", id = 11)["deviceNumber"])
    }

    @Test
    fun builtInNamesWithIdentifiersAreDropped() {
        assertEquals("mtk-kpd", TraceDevicePrivacy.shareableName(" mtk-kpd ", external = false))
        assertEquals("gpio-keys", TraceDevicePrivacy.shareableName("gpio-keys", external = false))
        assertNull(TraceDevicePrivacy.shareableName("Power Keyboard-A1B2C3D4E5", external = false))
        assertNull(TraceDevicePrivacy.shareableName("Keyboard SN 4711", external = false))
        assertNull(TraceDevicePrivacy.shareableName("kbd 00:1A:7D:DA:71:13", external = false))
        assertNull(TraceDevicePrivacy.shareableName("Logitech K380", external = true))
        assertNull(TraceDevicePrivacy.shareableName("", external = false))
    }

    @Test
    fun everyListedSettingIsARegisteredPlektraPreference() {
        TypingTrainingContext.calibrationSettingKeys.forEach { key ->
            assertTrue("$key is not a registered plektra_prefs key", BackupPreferenceContract.isExportable("plektra_prefs", key))
        }
    }
}
