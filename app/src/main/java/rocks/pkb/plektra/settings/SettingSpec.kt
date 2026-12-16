package rocks.pkb.plektra.settings

import rocks.pkb.plektra.backup.PreferenceValueType

/**
 * High-level functional domain of a setting. Used for UI grouping,
 * backup/sync data groups (#143), and natural-language capability search.
 */
enum class SettingDomain(val id: String, val displayName: String) {
    MODIFIERS("modifiers", "Modifiers, SYM & Navigation"),
    BAR_APPEARANCE("bar_appearance", "Keyboard Bar & Appearance"),
    TYPING("typing", "Text Input & Smart Typing"),
    SUGGESTIONS("suggestions", "Suggestions & Autocorrect"),
    LAYOUTS("layouts", "Layouts & Languages"),
    DEVICE_PROFILES("device_profiles", "Hardware & Device Profiles"),
    SPEECH("speech", "Voice Dictation"),
    SYSTEM("system", "System, Backup & Diagnostics")
}

/**
 * Sync scope for multi-device profiles (#28, #143, #144):
 * - [SHARED]: syncs across all devices by default.
 * - [DEVICE_OVERRIDE]: tied to a specific phone/keyboard profile; syncs only per-device.
 * - [LOCAL_ONLY]: never leaves the device (e.g. privacy counters, local paths, secrets).
 */
enum class SyncScope {
    SHARED,
    DEVICE_OVERRIDE,
    LOCAL_ONLY
}

enum class BackupPolicy {
    INCLUDE,
    DEVICE_SPECIFIC,
    EXCLUDE
}

enum class DirectBootPolicy {
    MIRROR,
    EXCLUDE
}

enum class SettingWriteAccess {
    USER_AND_API,
    USER_ONLY,
    FIRMWARE_PLANNED
}

enum class EInkMode(val storageValue: String) {
    AUTO("auto"),
    ON("on"),
    OFF("off");

    fun isActive(isEInkDeviceDetected: Boolean): Boolean = when (this) {
        AUTO -> isEInkDeviceDetected
        ON -> true
        OFF -> false
    }

    companion object {
        fun fromStorage(value: String?): EInkMode =
            entries.firstOrNull { it.storageValue.equals(value?.trim(), ignoreCase = true) } ?: AUTO
    }
}

/**
 * Runtime context used to resolve whether a stored setting is actually
 * effective right now, and why (#198, #228, Settings API explainEffective).
 */
data class EffectiveContext(
    val deviceProfile: String = "generic",
    val isPasswordOrRestrictedField: Boolean = false,
    val isHardwareKeyboardConnected: Boolean = true,
    val isClicksPowerKeyboardConnected: Boolean = false,
    val isHardwareOnlyMode: Boolean = false,
    val isRawModeApp: Boolean = false,
    val isEInkDevice: Boolean = false
)

data class EffectiveResolution<T>(
    val settingId: String,
    val storedValue: T,
    val effectiveValue: T,
    val isEffective: Boolean,
    val reason: String? = null
)

sealed interface SettingCodec<T : Any> {
    val valueType: PreferenceValueType
    fun coerce(raw: Any?): T?
    fun toStorageValue(value: T): Any
    fun fromStorageValue(raw: Any?): T?

    data object BooleanCodec : SettingCodec<Boolean> {
        override val valueType = PreferenceValueType.BOOLEAN
        override fun coerce(raw: Any?): Boolean? = when (raw) {
            is Boolean -> raw
            is String -> raw.lowercase().toBooleanStrictOrNull()
            else -> null
        }
        override fun toStorageValue(value: Boolean): Any = value
        override fun fromStorageValue(raw: Any?): Boolean? = coerce(raw)
    }

    data object IntCodec : SettingCodec<Int> {
        override val valueType = PreferenceValueType.INT
        override fun coerce(raw: Any?): Int? = when (raw) {
            is Int -> raw
            is Long -> if (raw in Int.MIN_VALUE..Int.MAX_VALUE) raw.toInt() else null
            is Number -> raw.toInt()
            is String -> raw.toIntOrNull()
            else -> null
        }
        override fun toStorageValue(value: Int): Any = value
        override fun fromStorageValue(raw: Any?): Int? = coerce(raw)
    }

    data object LongCodec : SettingCodec<Long> {
        override val valueType = PreferenceValueType.LONG
        override fun coerce(raw: Any?): Long? = when (raw) {
            is Long -> raw
            is Int -> raw.toLong()
            is Number -> raw.toLong()
            is String -> raw.toLongOrNull()
            else -> null
        }
        override fun toStorageValue(value: Long): Any = value
        override fun fromStorageValue(raw: Any?): Long? = coerce(raw)
    }

    data object FloatCodec : SettingCodec<Float> {
        override val valueType = PreferenceValueType.FLOAT
        override fun coerce(raw: Any?): Float? = when (raw) {
            is Float -> raw.takeIf { it.isFinite() }
            is Double -> raw.toFloat().takeIf { it.isFinite() }
            is Number -> raw.toFloat().takeIf { it.isFinite() }
            is String -> raw.toFloatOrNull()?.takeIf { it.isFinite() }
            else -> null
        }
        override fun toStorageValue(value: Float): Any = value
        override fun fromStorageValue(raw: Any?): Float? = coerce(raw)
    }

    data object StringCodec : SettingCodec<String> {
        override val valueType = PreferenceValueType.STRING
        override fun coerce(raw: Any?): String? = raw as? String
        override fun toStorageValue(value: String): Any = value
        override fun fromStorageValue(raw: Any?): String? = raw as? String
    }

    data object StringSetCodec : SettingCodec<Set<String>> {
        override val valueType = PreferenceValueType.STRING_SET
        override fun coerce(raw: Any?): Set<String>? = when (raw) {
            is Set<*> -> raw.mapNotNull { it as? String }.toSet()
            is Collection<*> -> raw.mapNotNull { it as? String }.toSet()
            else -> null
        }
        override fun toStorageValue(value: Set<String>): Any = value.toSet()
        override fun fromStorageValue(raw: Any?): Set<String>? = coerce(raw)
    }
}

sealed interface ValidationResult {
    data object Valid : ValidationResult
    data class Invalid(val message: String) : ValidationResult
}

/**
 * Single declarative definition of a Plektra setting.
 * Serves as the shared source of truth for storage, defaults, validation,
 * deep-link routing, BackupContract, DirectBoot mirroring, sync scoping,
 * and the natural-language Settings API.
 */
data class SettingSpec<T : Any>(
    val id: String,
    val storageKey: String,
    val domain: SettingDomain,
    val codec: SettingCodec<T>,
    val defaultResolver: (EffectiveContext) -> T,
    val title: String,
    val summary: String,
    val deepLinkId: String? = null,
    val searchKeywords: List<String> = emptyList(),
    val allowedValues: Set<T>? = null,
    val validator: (T) -> ValidationResult = { ValidationResult.Valid },
    val syncScope: SyncScope = SyncScope.SHARED,
    val backupPolicy: BackupPolicy = BackupPolicy.INCLUDE,
    val directBootPolicy: DirectBootPolicy = DirectBootPolicy.EXCLUDE,
    val writeAccess: SettingWriteAccess = SettingWriteAccess.USER_AND_API,
    val migrationVersion: Int = 1,
    val sideEffects: List<String> = emptyList(),
    val effectivenessResolver: (stored: T, context: EffectiveContext) -> EffectiveResolution<T> = { stored, _ ->
        EffectiveResolution(
            settingId = id,
            storedValue = stored,
            effectiveValue = stored,
            isEffective = true,
            reason = null
        )
    }
) {
    fun defaultValue(context: EffectiveContext = EffectiveContext()): T = defaultResolver(context)

    fun validate(value: T): ValidationResult {
        if (allowedValues != null && value !in allowedValues) {
            return ValidationResult.Invalid("Value '$value' is not in allowed values $allowedValues")
        }
        return validator(value)
    }
}

/**
 * Curated multi-setting recipe for answering "How do I achieve X?" cleanly
 * without guessing across disconnected individual toggles.
 */
data class CapabilityRecipe(
    val id: String,
    val title: String,
    val summary: String,
    val keywords: List<String>,
    val settingIds: List<String>,
    val recommendedChanges: Map<String, Any>,
    val prerequisites: List<String> = emptyList()
)
