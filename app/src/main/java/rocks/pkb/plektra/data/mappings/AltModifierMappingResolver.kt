package rocks.pkb.plektra.data.mappings

import android.content.Context
import android.content.res.AssetManager
import rocks.pkb.plektra.AltModifierBinding
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.SymPagesConfig
import rocks.pkb.plektra.data.layout.LayoutMappingRepository
import java.util.Collections

object AltModifierMappingResolver {
    private const val BASE_MAPPINGS_CACHE_MAX_ENTRIES = 8
    private const val KEY_SYM_MAPPINGS_CUSTOM = "sym_mappings_custom"
    private const val KEY_SYM_MAPPINGS_PAGE2_CUSTOM = "sym_mappings_page2_custom"
    private const val KEY_PHYSICAL_KEYBOARD_CURRENCY_SYMBOL = "physical_keyboard_currency_symbol"

    private data class BaseMappingsCacheKey(
        val filesDirPath: String?,
        val configuredBinding: AltModifierBinding,
        val effectiveBinding: AltModifierBinding,
        val firstEnabledKeyLayer: String?,
        val symCustomJson: String?,
        val symPage2CustomJson: String?,
        val physicalProfileOverride: String?,
        val resolvedDeviceProfileId: String?,
        val currencySymbolPref: String?
    )

    private val baseMappingsCacheLock = Any()
    private val baseMappingsCache = object : LinkedHashMap<BaseMappingsCacheKey, Map<Int, String>>(
        BASE_MAPPINGS_CACHE_MAX_ENTRIES + 1,
        0.75f,
        true
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<BaseMappingsCacheKey, Map<Int, String>>?
        ): Boolean = size > BASE_MAPPINGS_CACHE_MAX_ENTRIES
    }

    internal fun cacheKey(context: Context): Any = buildCacheKey(context)

    fun resolve(assets: AssetManager, context: Context): Map<Int, String> =
        LayoutMappingRepository.applyAltMappings(resolveBaseMappings(assets, context))

    // Keep cached device bindings separate from the active layout, which can
    // change without reloading the device profile.
    fun resolveBaseMappings(assets: AssetManager, context: Context): Map<Int, String> {
        val key = buildCacheKey(context)
        synchronized(baseMappingsCacheLock) {
            baseMappingsCache[key]?.let { return it }
        }
        val loaded = when (val binding = key.effectiveBinding) {
            AltModifierBinding.Emoji ->
                SettingsManager.getSymMappings(context).takeIf { it.isNotEmpty() }
                    ?: KeyMappingLoader.loadSymKeyMappings(assets)
            AltModifierBinding.Symbols ->
                SettingsManager.getSymMappingsPage2(context).takeIf { it.isNotEmpty() }
                    ?: KeyMappingLoader.loadSymKeyMappingsPage2(assets)
            AltModifierBinding.DeviceSym,
            AltModifierBinding.FirstEnabledSymKeyLayer ->
                DeviceSymMappingRepository.load(assets, context, key.resolvedDeviceProfileId)
            is AltModifierBinding.DeviceSymProfile ->
                DeviceSymMappingRepository.load(assets, context, binding.profileId)
        }
        val immutable = Collections.unmodifiableMap(LinkedHashMap(loaded))
        synchronized(baseMappingsCacheLock) {
            baseMappingsCache[key] = immutable
        }
        return immutable
    }

    private fun buildCacheKey(context: Context): BaseMappingsCacheKey {
        val configuredBinding = SettingsManager.getAltModifierBinding(context)
        val firstEnabledKeyLayer = if (configuredBinding == AltModifierBinding.FirstEnabledSymKeyLayer) {
            SettingsManager.getSymPagesConfig(context).firstEnabledKeyLayer()
        } else {
            null
        }
        val effectiveBinding = if (configuredBinding == AltModifierBinding.FirstEnabledSymKeyLayer) {
            when (firstEnabledKeyLayer) {
                SymPagesConfig.PAGE_EMOJI -> AltModifierBinding.Emoji
                SymPagesConfig.PAGE_SYMBOLS -> AltModifierBinding.Symbols
                else -> AltModifierBinding.DeviceSym
            }
        } else {
            configuredBinding
        }
        val prefs = SettingsManager.getPreferences(context)
        val symCustomJson = if (effectiveBinding == AltModifierBinding.Emoji) {
            prefs.getString(KEY_SYM_MAPPINGS_CUSTOM, null)
        } else {
            null
        }
        val symPage2CustomJson = if (effectiveBinding == AltModifierBinding.Symbols) {
            prefs.getString(KEY_SYM_MAPPINGS_PAGE2_CUSTOM, null)
        } else {
            null
        }
        val usesDeviceSym = effectiveBinding == AltModifierBinding.DeviceSym ||
            effectiveBinding == AltModifierBinding.FirstEnabledSymKeyLayer ||
            effectiveBinding is AltModifierBinding.DeviceSymProfile
        val physicalProfileOverride = if (usesDeviceSym) {
            SettingsManager.getPhysicalKeyboardProfileOverride(context)
        } else {
            null
        }
        val resolvedDeviceProfileId = when (effectiveBinding) {
            AltModifierBinding.DeviceSym,
            AltModifierBinding.FirstEnabledSymKeyLayer -> DeviceSymProfileResolver.resolve(context)
            is AltModifierBinding.DeviceSymProfile -> effectiveBinding.profileId
            else -> null
        }
        val currencySymbolPref = if (usesDeviceSym) {
            prefs.getString(KEY_PHYSICAL_KEYBOARD_CURRENCY_SYMBOL, null)
        } else {
            null
        }
        return BaseMappingsCacheKey(
            filesDirPath = context.filesDir?.path,
            configuredBinding = configuredBinding,
            effectiveBinding = effectiveBinding,
            firstEnabledKeyLayer = firstEnabledKeyLayer,
            symCustomJson = symCustomJson,
            symPage2CustomJson = symPage2CustomJson,
            physicalProfileOverride = physicalProfileOverride,
            resolvedDeviceProfileId = resolvedDeviceProfileId,
            currencySymbolPref = currencySymbolPref
        )
    }
}
