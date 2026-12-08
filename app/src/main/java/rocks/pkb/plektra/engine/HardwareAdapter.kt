package rocks.pkb.plektra.engine

/** Origin of a key or input event so every pressed key has a stable edge identity. */
enum class KeySource {
    PHYSICAL_IME,
    ACCESSIBILITY_BRIDGE,
    SOFTWARE_TOUCH
}

/** Stable identity of a physical or virtual key press from DOWN through REPEAT to UP / DISCONNECT. */
data class PhysicalKeyId(
    val source: KeySource,
    val deviceId: Int,
    val scanCode: Int,
    val keyCode: Int
)

enum class HardwareDeviceProfile {
    GENERIC,
    UNIHERTZ_TITAN2,
    UNIHERTZ_TITAN2_ELITE,
    CLICKS_POWER,
    BLACKBERRY_Q25,
    MINIMAL_PHONE
}

/** Device capability snapshot owned by [HardwareAdapterRegistry] — keeps device branching out of core routing. */
data class HardwareDeviceCapabilities(
    val profile: HardwareDeviceProfile,
    val hasPhysicalKeyboard: Boolean,
    val hasRoundedBottomCorners: Boolean = false,
    val supportsTwoRowLeds: Boolean = false,
    val defaultForwardDeleteOnShiftBackspace: Boolean = false,
    val defaultForwardDeleteOnAltBackspace: Boolean = false
)

enum class SemanticKey {
    CHARACTER,
    SPACE,
    BACKSPACE,
    ENTER,
    TAB,
    SHIFT,
    ALT,
    CTRL,
    SYM,
    LAUNCHER,
    ARROW_LEFT,
    ARROW_RIGHT,
    ARROW_UP,
    ARROW_DOWN,
    UNKNOWN
}

data class RawKeyEvent(
    val source: KeySource,
    val deviceId: Int,
    val scanCode: Int,
    val keyCode: Int,
    val unicodeChar: Char?,
    val isDown: Boolean,
    val repeatCount: Int = 0,
    val timestampMs: Long = 0L,
    val isAltPressedInMeta: Boolean = false,
    val isCtrlPressedInMeta: Boolean = false,
    val isShiftPressedInMeta: Boolean = false
)

data class FieldCapabilities(
    val isPasswordOrRestricted: Boolean = false,
    val isNumberOrPhoneField: Boolean = false,
    val isRawModeApp: Boolean = false,
    val supportsSuggestions: Boolean = true,
    val supportsAutoCorrect: Boolean = true,
    val supportsAutoCap: Boolean = true,
    val supportsVariations: Boolean = true
)

sealed interface SemanticInputEvent {
    data class KeyDown(
        val keyId: PhysicalKeyId,
        val key: SemanticKey,
        val letterOrSymbol: Char? = null,
        val repeatCount: Int = 0,
        val timestampMs: Long = 0L
    ) : SemanticInputEvent

    data class KeyUp(
        val keyId: PhysicalKeyId,
        val key: SemanticKey,
        val timestampMs: Long = 0L
    ) : SemanticInputEvent

    data class DeviceDisconnected(val deviceId: Int) : SemanticInputEvent

    data class EditorChanged(
        val sessionGeneration: Long,
        val capabilities: FieldCapabilities
    ) : SemanticInputEvent

    data class SelectionChanged(
        val sessionGeneration: Long,
        val selectionStart: Int,
        val selectionEnd: Int
    ) : SemanticInputEvent

    data class SuggestionTapped(
        val sessionGeneration: Long,
        val word: String,
        val currentWordLength: Int,
        val replacedText: String = "",
        val appendSpace: Boolean = true
    ) : SemanticInputEvent

    data class VariationTapped(
        val sessionGeneration: Long,
        val character: String
    ) : SemanticInputEvent
}

enum class BackspaceClassification {
    PASS_THROUGH,
    BACKWARD_DELETE_PLAIN,
    FORWARD_DELETE_PLAIN
}

/**
 * Hardware-specific input adapter. Translates raw Android/Accessibility/Touch key events
 * into clean [SemanticInputEvent]s and owns hardware-specific key/scan-code classification
 * without leaking device quirks into core service routing.
 */
interface HardwareAdapter {
    val capabilities: HardwareDeviceCapabilities
    fun normalize(raw: RawKeyEvent, altLayerActive: Boolean): SemanticInputEvent

    /** Whether [keyCode]/[scanCode] is a physical layer-modifier key specific to this device. */
    fun isLayerModifierKey(keyCode: Int, scanCode: Int): Boolean = false

    /**
     * Classifies a Backspace key press under active modifiers so device-specific forward-delete
     * and modifier-stripping rules stay in a single owner.
     */
    fun classifyBackspace(
        keyCode: Int,
        shiftActive: Boolean,
        altLayerActive: Boolean,
        ctrlActive: Boolean,
        shiftForwardDelete: Boolean = capabilities.defaultForwardDeleteOnShiftBackspace,
        altForwardDelete: Boolean = capabilities.defaultForwardDeleteOnAltBackspace
    ): BackspaceClassification = BackspaceClassification.PASS_THROUGH
}

class GenericHardwareAdapter(
    override val capabilities: HardwareDeviceCapabilities = HardwareDeviceCapabilities(
        profile = HardwareDeviceProfile.GENERIC,
        hasPhysicalKeyboard = true
    )
) : HardwareAdapter {
    override fun classifyBackspace(
        keyCode: Int,
        shiftActive: Boolean,
        altLayerActive: Boolean,
        ctrlActive: Boolean,
        shiftForwardDelete: Boolean,
        altForwardDelete: Boolean
    ): BackspaceClassification {
        if (keyCode != KEYCODE_DEL) return BackspaceClassification.PASS_THROUGH
        if (ctrlActive || (!shiftActive && !altLayerActive)) return BackspaceClassification.PASS_THROUGH
        val forward = (shiftActive && shiftForwardDelete) || (altLayerActive && altForwardDelete)
        return if (forward) {
            BackspaceClassification.FORWARD_DELETE_PLAIN
        } else {
            BackspaceClassification.BACKWARD_DELETE_PLAIN
        }
    }

    override fun normalize(raw: RawKeyEvent, altLayerActive: Boolean): SemanticInputEvent {
        val keyId = PhysicalKeyId(raw.source, raw.deviceId, raw.scanCode, raw.keyCode)
        val semanticKey = when (raw.keyCode) {
            KEYCODE_SHIFT_LEFT,
            KEYCODE_SHIFT_RIGHT -> SemanticKey.SHIFT
            KEYCODE_ALT_LEFT,
            KEYCODE_ALT_RIGHT -> SemanticKey.ALT
            KEYCODE_CTRL_LEFT,
            KEYCODE_CTRL_RIGHT -> SemanticKey.CTRL
            KEYCODE_SYM -> SemanticKey.SYM
            KEYCODE_META_LEFT,
            KEYCODE_META_RIGHT -> SemanticKey.LAUNCHER
            KEYCODE_DPAD_UP -> SemanticKey.ARROW_UP
            KEYCODE_DPAD_DOWN -> SemanticKey.ARROW_DOWN
            KEYCODE_DPAD_LEFT -> SemanticKey.ARROW_LEFT
            KEYCODE_DPAD_RIGHT -> SemanticKey.ARROW_RIGHT
            KEYCODE_SPACE -> SemanticKey.SPACE
            KEYCODE_DEL -> SemanticKey.BACKSPACE
            KEYCODE_ENTER -> SemanticKey.ENTER
            KEYCODE_TAB -> SemanticKey.TAB
            else -> if (raw.unicodeChar != null) SemanticKey.CHARACTER else SemanticKey.UNKNOWN
        }
        return if (raw.isDown) {
            SemanticInputEvent.KeyDown(
                keyId = keyId,
                key = semanticKey,
                letterOrSymbol = raw.unicodeChar,
                repeatCount = raw.repeatCount,
                timestampMs = raw.timestampMs
            )
        } else {
            SemanticInputEvent.KeyUp(keyId = keyId, key = semanticKey, timestampMs = raw.timestampMs)
        }
    }

    companion object {
        const val KEYCODE_DPAD_UP = 19
        const val KEYCODE_DPAD_DOWN = 20
        const val KEYCODE_DPAD_LEFT = 21
        const val KEYCODE_DPAD_RIGHT = 22
        const val KEYCODE_TAB = 61
        const val KEYCODE_SPACE = 62
        const val KEYCODE_SYM = 63
        const val KEYCODE_ENTER = 66
        const val KEYCODE_DEL = 67
        const val KEYCODE_ALT_LEFT = 57
        const val KEYCODE_ALT_RIGHT = 58
        const val KEYCODE_SHIFT_LEFT = 59
        const val KEYCODE_SHIFT_RIGHT = 60
        const val KEYCODE_CTRL_LEFT = 113
        const val KEYCODE_CTRL_RIGHT = 114
        const val KEYCODE_META_LEFT = 117
        const val KEYCODE_META_RIGHT = 118
    }
}

class HardwareAdapterRegistry(
    private val adapters: Map<HardwareDeviceProfile, HardwareAdapter> = mapOf(
        HardwareDeviceProfile.CLICKS_POWER to GenericHardwareAdapter(
            HardwareDeviceCapabilities(
                profile = HardwareDeviceProfile.CLICKS_POWER,
                hasPhysicalKeyboard = true
            )
        ),
        HardwareDeviceProfile.UNIHERTZ_TITAN2 to GenericHardwareAdapter(
            HardwareDeviceCapabilities(
                profile = HardwareDeviceProfile.UNIHERTZ_TITAN2,
                hasPhysicalKeyboard = true,
                supportsTwoRowLeds = true
            )
        ),
        HardwareDeviceProfile.UNIHERTZ_TITAN2_ELITE to GenericHardwareAdapter(
            HardwareDeviceCapabilities(
                profile = HardwareDeviceProfile.UNIHERTZ_TITAN2_ELITE,
                hasPhysicalKeyboard = true,
                hasRoundedBottomCorners = true,
                supportsTwoRowLeds = true
            )
        ),
        HardwareDeviceProfile.BLACKBERRY_Q25 to GenericHardwareAdapter(
            HardwareDeviceCapabilities(
                profile = HardwareDeviceProfile.BLACKBERRY_Q25,
                hasPhysicalKeyboard = true
            )
        ),
        HardwareDeviceProfile.MINIMAL_PHONE to GenericHardwareAdapter(
            HardwareDeviceCapabilities(
                profile = HardwareDeviceProfile.MINIMAL_PHONE,
                hasPhysicalKeyboard = true
            )
        ),
        HardwareDeviceProfile.GENERIC to GenericHardwareAdapter()
    )
) {
    fun adapterFor(profile: HardwareDeviceProfile): HardwareAdapter =
        adapters[profile] ?: adapters.getValue(HardwareDeviceProfile.GENERIC)

    fun profileForId(profileId: String?): HardwareDeviceProfile =
        when (profileId?.trim()?.lowercase()) {
            "clicks_power" -> HardwareDeviceProfile.CLICKS_POWER
            "titan2elite_qwerty", "titan2-elite" -> HardwareDeviceProfile.UNIHERTZ_TITAN2_ELITE
            "titan2" -> HardwareDeviceProfile.UNIHERTZ_TITAN2
            "q25" -> HardwareDeviceProfile.BLACKBERRY_Q25
            "mp01", "minimal-phone" -> HardwareDeviceProfile.MINIMAL_PHONE
            else -> HardwareDeviceProfile.GENERIC
        }

    fun adapterForProfileId(profileId: String?): HardwareAdapter =
        adapterFor(profileForId(profileId))
}
