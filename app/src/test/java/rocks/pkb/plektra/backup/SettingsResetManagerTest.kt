package rocks.pkb.plektra.backup

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rocks.pkb.plektra.ThemeTextureStore
import rocks.pkb.plektra.inputmethod.DirectBootKeyboardConfig
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SettingsResetManagerTest {
    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        prefs = context.getSharedPreferences("plektra_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    // --- Confirmation word ---

    @Test
    fun confirmationAcceptsTheWordIgnoringCaseAndSurroundingSpace() {
        listOf("reset", " Reset ", "RESET", "\treset\n").forEach {
            assertTrue("'$it' should confirm", SettingsResetManager.isConfirmationPhrase(it))
        }
    }

    @Test
    fun confirmationRejectsAnythingElse() {
        listOf("", " ", "rese", "resets", "re set", "reset all", "zurücksetzen").forEach {
            assertFalse("'$it' should not confirm", SettingsResetManager.isConfirmationPhrase(it))
        }
    }

    // --- The plan (no device state) ---

    @Test
    fun planRemovesBackedUpKeys() {
        val plan = SettingsResetManager.plan(
            currentPrefKeys = listOf(
                "swipe_to_delete",
                "keyboard_layout",
                "keyboard_theme_saved_themes",
                "sym_mappings_custom"
            ),
            existingFiles = emptyList()
        )
        assertEquals(
            setOf(
                "swipe_to_delete",
                "keyboard_layout",
                "keyboard_theme_saved_themes",
                "sym_mappings_custom"
            ),
            plan.prefKeysToRemove
        )
        assertTrue(plan.prefKeysKept.isEmpty())
    }

    @Test
    fun planKeepsWhatBackupDoesNotExportAndWhatTheResetDeliberatelyKeeps() {
        val notBackedUp = listOf(
            "tutorial_completed",
            "last_seen_whats_new_version",
            "dismissed_releases",
            "alt_shift_default_initialized",
            "some_future_key_backup_does_not_know"
        )
        val kept = listOf(
            "user_dictionary_entries",
            "snippets_v1",
            "auto_correct_custom_en",
            "trackpad_shizuku_device",
            "clicks_power_keyboard_snapshots_v1",
            "clicks_power_soc_calibration_PK-42",
            "titan2_layout_enabled",
            "titan2_elite_rounded_corner_insets",
            "physical_keyboard_profile_override"
        )
        val plan = SettingsResetManager.plan(notBackedUp + kept + "swipe_to_delete", emptyList())
        assertEquals(setOf("swipe_to_delete"), plan.prefKeysToRemove)
        assertEquals(kept.toSet(), plan.prefKeysKept)
    }

    @Test
    fun planKeepsDetectedDeviceKeysAndResetsDisplayGeometrySettings() {
        val detected = setOf("titan2_layout_enabled", "titan2_elite_rounded_corner_insets")
        val geometry = setOf(
            "titan2_elite_fill_bottom_corners",
            "titan2_elite_top_corner_multiplier",
            "titan2_elite_max_icon_shrink"
        )

        val plan = SettingsResetManager.plan(detected + geometry, emptyList())

        assertEquals(detected, plan.prefKeysKept)
        assertEquals(geometry, plan.prefKeysToRemove)
        detected.forEach {
            assertTrue("$it", "plektra_prefs:$it" in BackupPreferencePolicy.targetDeviceDerivedKeys)
        }
    }

    @Test
    fun everyKeptKeyIsOneThatBackupExports() {
        SettingsResetManager.keptPrefKeys.forEach {
            assertTrue("$it is not a backed-up key, so keeping it is a typo", BackupPreferenceContract.isExportable("plektra_prefs", it))
        }
        // One real backed-up key per kept family, so a renamed family cannot silently stop matching.
        val examples = listOf(
            "auto_correct_custom_en",
            "clicks_power_soc_calibration_PK-42"
        )
        assertEquals(SettingsResetManager.keptPrefKeyPrefixes.size, examples.size)
        SettingsResetManager.keptPrefKeyPrefixes.forEach { prefix ->
            val example = examples.single { it.startsWith(prefix) }
            assertTrue("$example is not backed up", BackupPreferenceContract.isExportable("plektra_prefs", example))
        }
    }

    @Test
    fun planDeletesSettingFilesAndKeepsDictionariesAndUserWords() {
        val plan = SettingsResetManager.plan(
            emptyList(),
            listOf(
                "ctrl_key_mappings.json",
                "variations.json",
                "locale_layout_mapping.json",
                "keyboard_layouts/mine.json",
                "typing_sounds/custom_pack/normal/a.wav",
                "user_defaults.json",
                "dictionary_packages.json",
                "dictionaries_serialized/custom/de.bin",
                "theme-images/texture-abc.png",
                "theme-images/source-abc.png",
                "something_unrelated.txt"
            )
        )
        assertEquals(
            listOf(
                "ctrl_key_mappings.json",
                "keyboard_layouts/mine.json",
                "locale_layout_mapping.json",
                "theme-images/source-abc.png",
                "theme-images/texture-abc.png",
                "typing_sounds/custom_pack/normal/a.wav",
                "variations.json"
            ),
            plan.filesToDelete
        )
    }

    @Test
    fun everyFileBackupSavesIsEitherDeletedOrKept() {
        val deleted = SettingsResetManager.deletedFileRoots
        val kept = SettingsResetManager.keptFileRoots
        assertTrue("a root is both deleted and kept", deleted.intersect(kept).isEmpty())
        assertEquals(
            "Backup saves a file root that Reset all settings has not decided about",
            FileBackupHelper.managedRestoreRoots() + ThemeTextureStore.DIRECTORY,
            deleted + kept
        )
    }

    // --- The reset on a device-like state ---

    @Test
    fun resetRestoresDefaultsAndKeepsUserContentAndSetupState() {
        prefs.edit()
            .putBoolean("swipe_to_delete", true)
            .putString("keyboard_layout", "my_custom")
            .putString("keyboard_theme_saved_themes", "[{}]")
            .putString("sym_mappings_custom", "{}")
            .putString("user_dictionary_entries", "hello")
            .putString("auto_correct_custom_en", "{}")
            .putString("trackpad_shizuku_device", "/dev/input/event3")
            .putBoolean("tutorial_completed", true)
            .putInt("last_seen_whats_new_version", 7)
            .putString("physical_keyboard_profile_override", "titan2")
            .putBoolean("titan2_layout_enabled", true)
            .putBoolean("titan2_elite_rounded_corner_insets", true)
            .putBoolean("titan2_elite_fill_bottom_corners", false)
            .putInt("titan2_elite_max_icon_shrink", 50)
            .commit()
        val notes = context.getSharedPreferences("notes", Context.MODE_PRIVATE)
        notes.edit().putString("body", "my note").commit()

        val ctrlMappings = file("ctrl_key_mappings.json").apply { writeText("{\"custom\":true}") }
        file("variations.json").writeText("{}")
        file("locale_layout_mapping.json").writeText("{}")
        file("keyboard_layouts/mine.json").writeText("{}")
        file("typing_sounds/custom_pack/normal/a.wav").writeText("RIFF")
        file("user_defaults.json").writeText("[{\"w\":\"hello\",\"f\":3}]")
        file("dictionary_packages.json").writeText("{}")
        file("dictionaries_serialized/custom/de.bin").writeText("dictionary")
        val themeImage = file("theme-images/texture-abc.png").apply { writeText("png") }
        val themeRevision = ThemeTextureStore.revision

        val result = SettingsResetManager.resetBlocking(context)

        assertTrue("reset failed: $result", result is SettingsResetResult.Success)

        // Removed: backed-up settings, including custom SYM mappings.
        assertFalse(prefs.contains("swipe_to_delete"))
        assertFalse(prefs.contains("keyboard_layout"))
        assertFalse(prefs.contains("keyboard_theme_saved_themes"))
        assertFalse(prefs.contains("sym_mappings_custom"))
        assertFalse(prefs.contains("titan2_elite_fill_bottom_corners"))
        assertFalse(prefs.contains("titan2_elite_max_icon_shrink"))
        // Removed: theme photos, and the cached bitmaps are invalidated.
        assertTrue(
            "theme image was not planned: $result",
            "theme-images/texture-abc.png" in (result as SettingsResetResult.Success).deletedFiles
        )
        assertFalse(themeImage.exists())
        assertFalse(file("theme-images").exists())
        assertTrue(ThemeTextureStore.revision > themeRevision)
        // Kept: detected device settings.
        assertTrue(prefs.getBoolean("titan2_layout_enabled", false))
        assertTrue(prefs.getBoolean("titan2_elite_rounded_corner_insets", false))
        // Kept: words, the trackpad's Shizuku device, onboarding, device identity.
        assertEquals("hello", prefs.getString("user_dictionary_entries", null))
        assertEquals("{}", prefs.getString("auto_correct_custom_en", null))
        assertEquals("/dev/input/event3", prefs.getString("trackpad_shizuku_device", null))
        assertTrue(prefs.getBoolean("tutorial_completed", false))
        assertEquals(7, prefs.getInt("last_seen_whats_new_version", 0))
        assertEquals("titan2", prefs.getString("physical_keyboard_profile_override", null))
        assertEquals("my note", notes.getString("body", null))

        // Deleted files: the custom Ctrl mappings are gone or back to the bundled default.
        assertTrue(!ctrlMappings.exists() || ctrlMappings.readText() != "{\"custom\":true}")
        assertFalse(file("variations.json").exists())
        assertFalse(file("locale_layout_mapping.json").exists())
        assertFalse(file("keyboard_layouts/mine.json").exists())
        assertFalse(file("typing_sounds").exists())
        // Kept files: the user's words and the downloaded dictionaries.
        assertEquals("[{\"w\":\"hello\",\"f\":3}]", file("user_defaults.json").readText())
        assertEquals("{}", file("dictionary_packages.json").readText())
        assertEquals("dictionary", file("dictionaries_serialized/custom/de.bin").readText())
    }

    @Test
    fun aPartialFailureKeepsPreferencesAndStillRefreshesAndPublishes() {
        val markers = listOf(
            "nav_mode_mappings_updated",
            "variations_updated",
            "keyboard_layout_auto_mapping_updated",
            "typing_sound_updated_at"
        )
        val editor = prefs.edit().putBoolean("swipe_to_delete", true)
        markers.forEach { editor.putLong(it, -1L) }
        editor.commit()
        val stuck = file("keyboard_layouts/mine.json").apply { writeText("{}") }
        val variations = file("variations.json").apply { writeText("{}") }
        val themeImage = file("theme-images/texture-abc.png").apply { writeText("png") }
        val ctrlMappings = file("ctrl_key_mappings.json").apply { writeText("{\"custom\":true}") }
        assertTrue(DirectBootKeyboardConfig.refresh(context))
        assertEquals(-1L, DirectBootKeyboardConfig(context).read()["variations_updated"])
        val themeRevision = ThemeTextureStore.revision
        val readOnly = stuck.parentFile!!
        assertTrue(readOnly.setWritable(false))

        val result = try {
            assumeFalse("this user can write to a read-only directory", readOnly.canWrite())
            SettingsResetManager.resetBlocking(context)
        } finally {
            readOnly.setWritable(true)
        }

        assertTrue("reset did not fail: $result", result is SettingsResetResult.Failure)
        val reason = (result as SettingsResetResult.Failure).reason
        assertTrue(reason, "keyboard_layouts/mine.json" in reason)
        // Preferences are untouched; what could be deleted is gone.
        assertTrue(prefs.getBoolean("swipe_to_delete", false))
        assertTrue(stuck.exists())
        assertFalse(variations.exists())
        assertFalse(themeImage.exists())
        // Cache, markers and the copy used before unlock still follow the files.
        assertTrue(ThemeTextureStore.revision > themeRevision)
        markers.forEach { assertNotEquals("$it was not refreshed", -1L, prefs.getLong(it, -1L)) }
        assertTrue(!ctrlMappings.exists() || ctrlMappings.readText() != "{\"custom\":true}")
        assertEquals(
            prefs.getLong("variations_updated", -1L),
            DirectBootKeyboardConfig(context).read()["variations_updated"]
        )
    }

    @Test
    fun aSecondResetChangesNothingAndStillSucceeds() {
        prefs.edit().putBoolean("swipe_to_delete", true).putString("user_dictionary_entries", "hello").commit()
        file("variations.json").writeText("{}")
        assertTrue(SettingsResetManager.resetBlocking(context) is SettingsResetResult.Success)
        val afterFirst = prefs.all.filterKeys { it != "nav_mode_mappings_updated" && it != "variations_updated" &&
            it != "keyboard_layout_auto_mapping_updated" && it != "typing_sound_updated_at" }

        val second = SettingsResetManager.resetBlocking(context)

        assertTrue(second is SettingsResetResult.Success)
        assertTrue((second as SettingsResetResult.Success).removedPrefKeys.isEmpty())
        assertEquals(
            afterFirst,
            prefs.all.filterKeys { it != "nav_mode_mappings_updated" && it != "variations_updated" &&
                it != "keyboard_layout_auto_mapping_updated" && it != "typing_sound_updated_at" }
        )
        assertFalse(file("variations.json").exists())
    }

    @Test
    fun resetFiresPerKeyListenersAndNeverAClearWithANullKey() {
        prefs.edit().putBoolean("swipe_to_delete", true).putString("keyboard_layout", "my_custom").commit()
        shadowOf(Looper.getMainLooper()).idle()
        val seen = mutableListOf<String?>()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> seen.add(key) }
        prefs.registerOnSharedPreferenceChangeListener(listener)

        SettingsResetManager.resetBlocking(context)
        shadowOf(Looper.getMainLooper()).idle()
        prefs.unregisterOnSharedPreferenceChangeListener(listener)

        assertTrue("swipe_to_delete listener did not fire: $seen", "swipe_to_delete" in seen)
        assertTrue("keyboard_layout listener did not fire: $seen", "keyboard_layout" in seen)
        assertFalse("a null key means clear() was used: $seen", null in seen)
        assertNotEquals(0, seen.size)
    }

    private fun file(relative: String): File =
        File(context.filesDir, relative).also { it.parentFile?.mkdirs() }
}
