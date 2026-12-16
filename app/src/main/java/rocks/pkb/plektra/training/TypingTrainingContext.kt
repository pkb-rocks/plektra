package rocks.pkb.plektra.training

import android.content.Context
import android.os.Build
import android.view.InputDevice
import android.view.WindowManager
import kotlinx.serialization.Serializable
import rocks.pkb.plektra.BuildConfig
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.inputmethod.DeviceSpecific
import rocks.pkb.plektra.inputmethod.aospkeyboard.TraceDevicePrivacy
import kotlin.math.hypot

/** Everything needed to attribute a session to a device, keyboard and configuration later. */
@Serializable
data class TypingTrainingContext(
    val capturedAtEpochMs: Long,
    val build: Map<String, String>,
    val app: Map<String, String>,
    val plektraDevice: Map<String, String>,
    val display: Map<String, String>,
    val inputDevices: List<Map<String, String>>,
    /** Plektra settings from [shareableSettings]; values flattened to strings. */
    val settings: Map<String, String>
) {
    companion object {
        /**
         * Plektra settings that shape how touches and key presses become text, which calibration and
         * key-detection analysis need. Positive list: a setting is shared only once it is added
         * here, so new keys, app lists, accessory identities and personal content stay on the device.
         */
        internal val calibrationSettingKeys: Set<String> = setOf(
            // Layout, keyboard mode and on-screen geometry
            "keyboard_layout",
            "keyboard_layout_auto_by_locale",
            "keyboard_layout_list",
            "physical_keyboard_profile_override",
            "software_keyboard_mode",
            "software_keyboard_layout_style",
            "software_keyboard_number_row_enabled",
            "software_keyboard_key_hints_enabled",
            "software_keyboard_left_modifier_key",
            "software_keyboard_right_modifier_key",
            "software_keyboard_emoji_page_in_cycle",
            "hardware_only_mode",
            "slim_mode_override",
            "titan2_layout_enabled",
            "titan2_elite_rounded_corner_insets",
            "titan2_elite_fill_bottom_corners",
            // Touch resolution and key correction
            "software_keyboard_nearest_key_touch_enabled",
            "software_keyboard_key_correction_enabled",
            "software_keyboard_key_correction_profiles",
            "software_keyboard_long_press_layer_popup_enabled",
            "software_keyboard_long_press_layer_popup_below_key",
            "use_keyboard_proximity",
            // Timing, long press and key filters
            "long_press_threshold",
            "long_press_modifier",
            "bounce_keys_enabled",
            "bounce_keys_delay_ms",
            "bounce_keys_character_keys_enabled",
            "bounce_keys_modifier_keys_enabled",
            "bounce_keys_space_enabled",
            "bounce_keys_enter_enabled",
            "bounce_keys_backspace_enabled",
            "overlapping_keys_enabled",
            "clicks_overlapping_keys_enabled",
            "clicks_overlapping_keys_mode",
            "clicks_number_row_input_mode",
            "clicks_number_row_repeat_enabled",
            // Modifiers and hardware button modes
            "shift_tap_latches",
            "alt_tap_latches",
            "ctrl_tap_latches",
            "alt_latch_stays_on_space",
            "ctrl_latch_stays_on_space",
            "clear_alt_on_space",
            "sym_auto_close",
            "sym_auto_close_on_touch",
            "shift_backspace_delete",
            "alt_backspace_delete",
            "backspace_at_start_delete",
            "clicks_button_mode",
            "clicks_meta_button_mode",
            "clicks_alt_button_mode",
            "clicks_microphone_button_mode",
            "mp01_mic_button_mode",
            // Feedback while typing
            "tap_haptic_use_system",
            "tap_haptic_duration_ms",
            "typing_sound_mode",
            "typing_sound_output_mode",
            // Text processing that changes what is committed
            "suggestions_enabled",
            "auto_correct_enabled",
            "auto_correct_enabled_languages",
            "auto_replace_on_space_enter",
            "max_auto_replace_distance",
            "accent_matching_enabled",
            "use_edit_type_ranking",
            "auto_capitalize_first_letter",
            "auto_capitalize_after_period",
            "auto_capitalize_respect_manual_shift_off",
            "double_space_to_period",
            "comma_space",
            "auto_space_after_suggestion",
            "auto_space_punctuation",
            "space_after_punctuation",
            "smart_quotes",
            "smart_quotes_style",
            "mid_word_quote_to_apostrophe",
            "spaced_hyphen_to_en_dash",
            "spaced_hyphen_dash_style",
            "french_punctuation_spacing",
            "french_punctuation_only_french",
            // Trackpad gestures on hardware keyboards
            "trackpad_gestures_enabled",
            "trackpad_swipe_threshold",
            "trackpad_suggestion_swipe_threshold",
            "trackpad_delete_swipe_threshold",
            "trackpad_provider",
            "swipe_to_delete",
            "swipe_incremental_threshold"
        )

        /** The listed settings, with values flattened to strings. */
        internal fun shareableSettings(all: Map<String, *>): Map<String, String> = all
            .filterKeys { key -> key in calibrationSettingKeys }
            .mapValues { (_, value) ->
                when (value) {
                    is Set<*> -> value.map { it.toString() }.sorted().joinToString(prefix = "[", postfix = "]")
                    else -> value.toString()
                }
            }
            .toSortedMap()

        /**
         * [deviceNumber] numbers keyboards within the session (see [TypingTrainingContextTimeline.deviceNumber]),
         * so the stable Android descriptor never leaves the device.
         */
        /** The shareable part of a keyboard: no descriptor, and a name only for built-in keyboards. */
        internal fun inputDeviceValues(
            device: TrainingInputDevice,
            deviceNumber: (descriptor: String, androidDeviceId: Int) -> Int
        ): Map<String, String> = buildMap {
            put("id", device.id.toString())
            put("deviceNumber", deviceNumber(device.descriptor, device.id).toString())
            TraceDevicePrivacy.shareableName(device.name, device.external)?.let { put("name", it) }
            put("vendorId", device.vendorId.toString())
            put("productId", device.productId.toString())
            put("keyboardType", device.keyboardType.toString())
            put("sources", "0x" + Integer.toHexString(device.sources))
            put("external", device.external.toString())
            put("virtual", device.virtual.toString())
        }

        fun capture(context: Context, deviceNumber: (descriptor: String, androidDeviceId: Int) -> Int): TypingTrainingContext {
            val metrics = context.resources.displayMetrics
            val configuration = context.resources.configuration
            @Suppress("DEPRECATION")
            val display = context.getSystemService(WindowManager::class.java)?.defaultDisplay
            val identity = DeviceSpecific.detectedDeviceIdentity()
            return TypingTrainingContext(
                capturedAtEpochMs = System.currentTimeMillis(),
                build = buildMap {
                    put("brand", Build.BRAND)
                    put("manufacturer", Build.MANUFACTURER)
                    put("model", Build.MODEL)
                    put("device", Build.DEVICE)
                    put("product", Build.PRODUCT)
                    put("hardware", Build.HARDWARE)
                    put("board", Build.BOARD)
                    put("fingerprint", Build.FINGERPRINT)
                    put("display", Build.DISPLAY)
                    put("release", Build.VERSION.RELEASE ?: "")
                    put("sdk", Build.VERSION.SDK_INT.toString())
                    put("securityPatch", Build.VERSION.SECURITY_PATCH ?: "")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        put("socManufacturer", Build.SOC_MANUFACTURER)
                        put("socModel", Build.SOC_MODEL)
                        put("sku", Build.SKU)
                    }
                },
                app = mapOf(
                    "package" to context.packageName,
                    "versionName" to BuildConfig.VERSION_NAME,
                    "versionCode" to BuildConfig.VERSION_CODE.toString(),
                    "buildType" to BuildConfig.BUILD_TYPE,
                    "flavor" to BuildConfig.FLAVOR,
                    "releaseChannel" to BuildConfig.RELEASE_CHANNEL,
                    // Empty when the build had no git checkout.
                    "gitCommit" to BuildConfig.GIT_COMMIT,
                    // "true", "false" or "unknown".
                    "gitDirty" to BuildConfig.GIT_DIRTY
                ),
                plektraDevice = mapOf(
                    "stableId" to (identity.stableId ?: ""),
                    "displayName" to identity.displayName,
                    "physicalKeyboard" to DeviceSpecific.physicalKeyboardName(),
                    "keyboardFamily" to DeviceSpecific.keyboardName(),
                    "profileOverride" to SettingsManager.getPhysicalKeyboardProfileOverride(context).toString()
                ),
                display = buildMap {
                    put("widthPx", metrics.widthPixels.toString())
                    put("heightPx", metrics.heightPixels.toString())
                    put("densityDpi", metrics.densityDpi.toString())
                    put("density", metrics.density.toString())
                    put("xdpi", metrics.xdpi.toString())
                    put("ydpi", metrics.ydpi.toString())
                    put("diagonalInches", "%.2f".format(hypot(metrics.widthPixels / metrics.xdpi, metrics.heightPixels / metrics.ydpi)))
                    put("fontScale", configuration.fontScale.toString())
                    put("screenWidthDp", configuration.screenWidthDp.toString())
                    put("screenHeightDp", configuration.screenHeightDp.toString())
                    put("smallestScreenWidthDp", configuration.smallestScreenWidthDp.toString())
                    put("uiMode", configuration.uiMode.toString())
                    put("hardKeyboardHidden", configuration.hardKeyboardHidden.toString())
                    put("keyboard", configuration.keyboard.toString())
                    display?.let {
                        put("displayId", it.displayId.toString())
                        put("refreshRate", it.refreshRate.toString())
                        put("rotation", it.rotation.toString())
                    }
                },
                inputDevices = InputDevice.getDeviceIds().toList().mapNotNull(InputDevice::getDevice)
                    .filter { device ->
                        (device.sources and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD ||
                            device.keyboardType != InputDevice.KEYBOARD_TYPE_NONE
                    }
                    .map { device -> inputDeviceValues(TypingTrainingInputDeviceObserver.trainingDevice(device), deviceNumber) },
                settings = shareableSettings(SettingsManager.getPreferences(context).all)
            )
        }
    }
}
