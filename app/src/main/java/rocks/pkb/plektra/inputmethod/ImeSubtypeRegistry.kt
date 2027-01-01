package rocks.pkb.plektra.inputmethod

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.WritingSetupSelection
import rocks.pkb.plektra.WritingStyle
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils.localeString
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils.setAdditionalInputMethodSubtypesCompat
import java.util.Locale

/**
 * Manages IME subtype registration, cache refreshes, locale/layout-set lookups,
 * and subtype-change handling for [PhysicalKeyboardInputMethodService].
 */
internal class ImeSubtypeRegistry(
    private val context: Context,
    private val serviceClass: Class<out InputMethodService>
) {

    companion object {
        private const val TAG = "PlektraInputMethod"
    }

    /**
     * Registers additional subtypes (custom input styles) with the system.
     * Called on startup and when custom input styles are modified.
     */
    fun registerAdditionalSubtypes() {
        try {
            val imm = context.getSystemService(InputMethodManager::class.java)

            // Get IME ID - try both formats
            val componentName = ComponentName(context, serviceClass)
            val imeIdShort = componentName.flattenToShortString()
            val imeIdFull = componentName.flattenToString()

            // Find the actual IME in the system list to get the correct ID format
            val inputMethodInfo = imm.inputMethodList.firstOrNull { info ->
                info.packageName == context.packageName &&
                    info.serviceName == serviceClass.name
            }

            val imeId = inputMethodInfo?.id ?: imeIdFull

            Log.d(TAG, "Registering additional subtypes")
            Log.d(TAG, "Component: $componentName")
            Log.d(TAG, "IME ID (short): $imeIdShort")
            Log.d(TAG, "IME ID (full): $imeIdFull")
            Log.d(TAG, "IME ID (from system): ${inputMethodInfo?.id}")
            Log.d(TAG, "Using IME ID: $imeId")
            Log.d(TAG, "IME found in system: ${inputMethodInfo != null}")

            val prefString = SettingsManager.getCustomInputStyles(context)
            Log.d(TAG, "Custom input styles pref string: $prefString")

            val subtypes = AdditionalSubtypeUtils.createAdditionalSubtypesArray(
                prefString,
                context.assets,
                context
            )

            Log.d(TAG, "Created ${subtypes.size} additional subtypes")
            subtypes.forEachIndexed { index, subtype ->
                Log.d(TAG, "Subtype $index: locale=${subtype.localeString()}, nameResId=${subtype.nameResId}, extraValue=${subtype.extraValue}")
            }

            if (subtypes.isNotEmpty() && inputMethodInfo != null) {
                // Note: setAdditionalInputMethodSubtypes is deprecated but still works on most Android versions
                // The subtypes will appear in the IME picker but may need to be enabled manually by the user
                setAdditionalInputMethodSubtypesCompat(imm, imeId, subtypes)
                Log.d(TAG, "Successfully called setAdditionalInputMethodSubtypes with ${subtypes.size} subtypes")

                // Send broadcast to notify system of IME subtype changes (if supported)
                try {
                    val intent = Intent("android.view.InputMethod.SUBTYPE_CHANGED").apply {
                        setPackage("android")
                        putExtra("imeId", imeId)
                    }
                    context.sendBroadcast(intent)
                    Log.d(TAG, "Sent SUBTYPE_CHANGED broadcast")
                } catch (e: Exception) {
                    Log.w(TAG, "Could not send SUBTYPE_CHANGED broadcast", e)
                }

                // Try to explicitly enable the additional subtypes after a delay
                // This ensures the system has processed the registration first
                Handler(Looper.getMainLooper()).postDelayed({
                    try {
                        // Re-fetch InputMethodInfo to get updated subtype list
                        val updatedInfo = imm.inputMethodList.firstOrNull {
                            it.packageName == context.packageName &&
                                it.serviceName == serviceClass.name
                        }

                        if (updatedInfo != null) {
                            // Get all subtypes from InputMethodInfo (including base from method.xml and additional)
                            val allSubtypes = mutableListOf<InputMethodSubtype>()
                            for (i in 0 until updatedInfo.subtypeCount) {
                                allSubtypes.add(updatedInfo.getSubtypeAt(i))
                            }

                            // Get current system locales to filter out removed ones
                            val currentSystemLocales = getSystemEnabledLocales()
                            val systemLanguageCodes = currentSystemLocales.map { locale ->
                                locale.split("_").first().lowercase()
                            }.toSet()

                            // Filter ALL subtypes (base + additional) to keep only visible, valid input styles.
                            val validSubtypes = allSubtypes.filter { subtype ->
                                AdditionalSubtypeUtils.shouldKeepSubtype(
                                    context,
                                    context.assets,
                                    subtype,
                                    currentSystemLocales,
                                    systemLanguageCodes
                                )
                            }

                            // Convert to hash codes for setExplicitlyEnabledInputMethodSubtypes
                            val validEnabledHashCodes = validSubtypes.map { it.hashCode() }.toIntArray()

                            // Always update enabled subtypes, even if empty (to disable removed ones)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                imm.setExplicitlyEnabledInputMethodSubtypes(
                                    updatedInfo.id,
                                    validEnabledHashCodes
                                )
                                val removedBase = allSubtypes.count { !AdditionalSubtypeUtils.isAdditionalSubtype(it) } -
                                    validSubtypes.count { !AdditionalSubtypeUtils.isAdditionalSubtype(it) }
                                val removedAdditional = subtypes.size - validSubtypes.count { AdditionalSubtypeUtils.isAdditionalSubtype(it) }
                                Log.d(TAG, "Updated enabled subtypes: ${validEnabledHashCodes.size} valid (removed $removedBase base, $removedAdditional additional)")
                            } else {
                                Log.d(TAG, "Skipping explicit subtype enable: requires Android 14+")
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not explicitly enable subtypes", e)
                        e.printStackTrace()
                    }
                }, 500) // Wait 500ms for system to process registration
            } else {
                // Even when there are no additional subtypes, we should still filter enabled subtypes
                // to remove base subtypes corresponding to removed system locales
                if (inputMethodInfo != null) {
                    Handler(Looper.getMainLooper()).postDelayed({
                        try {
                            val updatedInfo = imm.inputMethodList.firstOrNull {
                                it.packageName == context.packageName &&
                                    it.serviceName == serviceClass.name
                            }

                            if (updatedInfo != null) {
                                // Get all subtypes from InputMethodInfo (base subtypes from method.xml)
                                val allSubtypes = mutableListOf<InputMethodSubtype>()
                                for (i in 0 until updatedInfo.subtypeCount) {
                                    allSubtypes.add(updatedInfo.getSubtypeAt(i))
                                }

                                val currentSystemLocales = getSystemEnabledLocales()
                                val systemLanguageCodes = currentSystemLocales.map { locale ->
                                    locale.split("_").first().lowercase()
                                }.toSet()

                                // Filter to keep only visible subtypes with valid system locales.
                                val validSubtypes = allSubtypes.filter { subtype ->
                                    AdditionalSubtypeUtils.shouldKeepSubtype(
                                        context,
                                        context.assets,
                                        subtype,
                                        currentSystemLocales,
                                        systemLanguageCodes
                                    )
                                }

                                val validEnabledHashCodes = validSubtypes.map { it.hashCode() }.toIntArray()

                                // Always update to disable removed subtypes
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                    imm.setExplicitlyEnabledInputMethodSubtypes(
                                        updatedInfo.id,
                                        validEnabledHashCodes
                                    )
                                    Log.d(TAG, "Filtered base subtypes: kept ${validEnabledHashCodes.size}, removed ${allSubtypes.size - validSubtypes.size}")
                                } else {
                                    Log.d(TAG, "Skipping base subtype filter update: requires Android 14+")
                                }
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Could not filter enabled subtypes", e)
                        }
                    }, 500)
                }

                if (subtypes.isEmpty()) {
                    Log.d(TAG, "No subtypes to register")
                } else {
                    Log.w(TAG, "Cannot register subtypes: InputMethodInfo not found")
                }
            }

            // Refresh subtype caches if needed
            refreshSubtypeCaches()

            // Force a small delay to ensure system processes the registration
            Handler(Looper.getMainLooper()).postDelayed({
                try {
                    val verifyInfo = imm.inputMethodList.firstOrNull {
                        it.packageName == context.packageName &&
                            it.serviceName == serviceClass.name
                    }
                    if (verifyInfo != null) {
                        // Check all subtypes (enabled and disabled)
                        val allSubtypes = imm.getEnabledInputMethodSubtypeList(verifyInfo, true)
                        Log.d(TAG, "Verification: ${allSubtypes.size} total subtypes found after registration")
                        allSubtypes.forEachIndexed { index, subtype ->
                            val isAdditional = AdditionalSubtypeUtils.isAdditionalSubtype(subtype)
                            Log.d(TAG, "Subtype $index: locale=${subtype.localeString()}, isAdditional=$isAdditional, extraValue=${subtype.extraValue}")
                        }

                        // Also try to get subtypes directly from InputMethodInfo
                        try {
                            val subtypeCount = verifyInfo.subtypeCount
                            Log.d(TAG, "InputMethodInfo reports $subtypeCount subtypes")
                            for (i in 0 until subtypeCount) {
                                val subtype = verifyInfo.getSubtypeAt(i)
                                val isAdditional = AdditionalSubtypeUtils.isAdditionalSubtype(subtype)
                                Log.d(TAG, "InputMethodInfo subtype $i: locale=${subtype.localeString()}, isAdditional=$isAdditional, extraValue=${subtype.extraValue}")
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Error getting subtypes from InputMethodInfo", e)
                        }
                    } else {
                        Log.w(TAG, "IME not found in system list for verification")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error verifying subtype registration", e)
                }
            }, 1000)
        } catch (e: Exception) {
            Log.e(TAG, "Error registering additional subtypes", e)
            e.printStackTrace()
        }
    }

    /**
     * Updates additional IME subtypes from SharedPreferences.
     * This must be called from within the IME service process.
     */
    fun updateAdditionalSubtypes() {
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            val packageName = context.packageName
            val serviceName = serviceClass.name

            val imeInfo = imm.enabledInputMethodList.find {
                it.packageName == packageName &&
                    it.serviceName == serviceName
            } ?: run {
                Log.w(TAG, "IME not found, cannot update additional subtypes")
                return
            }

            val imeId = imeInfo.id
            val additionalSubtypes = SettingsManager.getAdditionalImeSubtypes(context)

            Log.d(TAG, "Updating additional subtypes from IME service: ${additionalSubtypes.joinToString(", ")}")

            if (additionalSubtypes.isEmpty()) {
                // Clear additional subtypes
                setAdditionalInputMethodSubtypesCompat(imm, imeId, emptyArray())
                Log.d(TAG, "Cleared additional subtypes")
                return
            }

            // Build subtypes
            val subtypes = additionalSubtypes.map { langCode ->
                val localeTag = getLocaleTagForLanguage(langCode)
                val nameResId = getSubtypeNameResourceId(langCode)
                InputMethodSubtype.InputMethodSubtypeBuilder()
                    .setSubtypeNameResId(nameResId)
                    .setSubtypeLocale(localeTag)
                    .setSubtypeMode("keyboard")
                    .setSubtypeExtraValue("noSuggestions=true")
                    .build()
            }

            setAdditionalInputMethodSubtypesCompat(imm, imeId, subtypes.toTypedArray())
            Log.d(TAG, "Updated ${subtypes.size} additional subtypes from IME service")

            // Verify
            val verifySubtypes = imm.getEnabledInputMethodSubtypeList(imeInfo, true)
            Log.d(TAG, "Verification: Android reports ${verifySubtypes.size} enabled subtypes after update")
            verifySubtypes.forEach { subtype ->
                val name = try {
                    if (subtype.nameResId != 0) {
                        context.getString(subtype.nameResId)
                    } else {
                        "N/A"
                    }
                } catch (e: Exception) {
                    "Error: ${e.message}"
                }
                Log.d(TAG, "  - locale: ${subtype.localeString()}, name: $name")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error updating additional subtypes from IME service", e)
        }
    }

    /**
     * Refreshes subtype caches after registration.
     * This ensures getEnabledInputMethodSubtypeList reflects the new subtypes.
     */
    fun refreshSubtypeCaches() {
        try {
            val imm = context.getSystemService(InputMethodManager::class.java)
            // Force refresh by getting the enabled subtypes list
            val inputMethodInfo = imm.inputMethodList.firstOrNull {
                it.id == context.packageName + "/" + serviceClass.name
            }
            if (inputMethodInfo != null) {
                val enabledSubtypes = imm.getEnabledInputMethodSubtypeList(inputMethodInfo, true)
                Log.d(TAG, "Refreshed subtype caches, ${enabledSubtypes.size} enabled subtypes")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error refreshing subtype caches", e)
        }
    }

    /**
     * Finds a subtype by locale.
     */
    fun findSubtypeByLocale(locale: String): InputMethodSubtype? {
        return try {
            val imm = context.getSystemService(InputMethodManager::class.java)
            val inputMethodInfo = imm.inputMethodList.firstOrNull {
                it.id == context.packageName + "/" + serviceClass.name
            }
            if (inputMethodInfo != null) {
                val enabledSubtypes = imm.getEnabledInputMethodSubtypeList(inputMethodInfo, true)
                AdditionalSubtypeUtils.findSubtypeByLocale(enabledSubtypes.toTypedArray(), locale)
            } else {
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error finding subtype by locale: $locale", e)
            null
        }
    }

    /**
     * Finds a subtype by locale and keyboard layout set.
     */
    fun findSubtypeByLocaleAndKeyboardLayoutSet(
        locale: String,
        layoutName: String
    ): InputMethodSubtype? {
        return try {
            val imm = context.getSystemService(InputMethodManager::class.java)
            val inputMethodInfo = imm.inputMethodList.firstOrNull {
                it.id == context.packageName + "/" + serviceClass.name
            }
            if (inputMethodInfo != null) {
                val enabledSubtypes = imm.getEnabledInputMethodSubtypeList(inputMethodInfo, true)
                AdditionalSubtypeUtils.findSubtypeByLocaleAndKeyboardLayoutSet(
                    enabledSubtypes.toTypedArray(),
                    locale,
                    layoutName
                )
            } else {
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error finding subtype by locale and layout: $locale:$layoutName", e)
            null
        }
    }

    /**
     * Gets the locale from an IME subtype.
     * Uses the configured writing language for this style, or the system locale before IME selection.
     */
    fun getLocaleFromSubtype(subtypeOverride: InputMethodSubtype? = null): Locale {
        val imm = context.getSystemService(InputMethodManager::class.java)
        val subtype = subtypeOverride ?: imm.currentInputMethodSubtype
        val subtypeLocale = subtype?.localeString()?.takeIf(String::isNotBlank)
        if (subtypeLocale == null) {
            WritingSetupSelection.pending(context)?.firstOrNull()?.let { return Locale.forLanguageTag(it) }
        }
        val raw = subtypeLocale ?: context.applicationContext.resources.configuration.locales[0].toLanguageTag()
        val layout = AdditionalSubtypeUtils.resolveInputStyleLayout(context.assets, context, subtype)
        if (subtypeLocale != null) WritingSetupSelection.bindFirstSubtype(context, WritingStyle(raw, layout))
        val localeString = SettingsManager.primaryWritingLanguage(context, raw, layout)
        return try {
            AdditionalSubtypeUtils.localeFromSubtypeString(localeString)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse locale from subtype: $localeString", e)
            Locale.ITALIAN
        }
    }

    fun getAdditionalSuggestionLocalesForActiveInputStyle(): List<Locale> {
        val imm = context.getSystemService(InputMethodManager::class.java)
        val subtype = imm.currentInputMethodSubtype
        val subtypeLocale = subtype?.localeString()?.takeIf(String::isNotBlank)
        if (subtypeLocale == null && SettingsManager.isExperimentalSuggestionsEnabled(context)) {
            WritingSetupSelection.pending(context)?.let { return it.drop(1).map(Locale::forLanguageTag) }
        }
        return AutoCorrector.resolveActiveAdditionalSuggestionLocales(
            context = context,
            subtypeLocale = subtypeLocale ?: context.applicationContext.resources.configuration.locales[0].toLanguageTag(),
            // The automatic layout can differ from the last manually selected layout.
            layout = AdditionalSubtypeUtils.resolveInputStyleLayout(context.assets, context, subtype)
        )
    }

    /**
     * Handles an IME subtype switch by updating suggestion locale/context and switching
     * to the layout resolved for the new input style.
     */
    fun handleCurrentInputMethodSubtypeChanged(
        newSubtype: InputMethodSubtype?,
        suggestionControllerReady: Boolean,
        directBootLocked: Boolean,
        shouldDisableSuggestions: Boolean,
        currentInputConnection: () -> InputConnection?,
        onUpdateSuggestionLocale: (Locale) -> Unit,
        onReadInitialSuggestionContext: (InputConnection?) -> Unit,
        onSwitchLayout: (String) -> Unit
    ) {
        // Dictionaries load after unlock, for the subtype current at that time.
        if (suggestionControllerReady && !directBootLocked) {
            val newLocale = getLocaleFromSubtype(newSubtype)
            onUpdateSuggestionLocale(newLocale)
            if (!shouldDisableSuggestions) {
                onReadInitialSuggestionContext(currentInputConnection())
            }
            if (Log.isLoggable(TAG, Log.DEBUG)) {
                Log.d(TAG, "IME subtype changed, updating locale to: ${newLocale.language}")
            }
        }

        val layoutToUse = AdditionalSubtypeUtils.resolveInputStyleLayout(context.assets, context, newSubtype)

        val currentLayout = SettingsManager.getKeyboardLayout(context)
        if (layoutToUse != currentLayout) {
            Log.d(TAG, "Switching layout for locale ${newSubtype?.localeString()}: $layoutToUse (was: $currentLayout)")
            onSwitchLayout(layoutToUse)
        } else {
            onSwitchLayout(layoutToUse)
        }
    }

    fun scheduleLocaleChangeSubtypesSync() {
        Handler(Looper.getMainLooper()).postDelayed({
            // First, remove system locales without dictionary that are no longer in system
            // (only when configuration changes, not when manually adding styles)
            AdditionalSubtypeUtils.removeSystemLocalesWithoutDictionary(context)
            // Then, auto-add new system locales without dictionary
            AdditionalSubtypeUtils.autoAddSystemLocalesWithoutDictionary(context)
            registerAdditionalSubtypes()
        }, 500) // Small delay to ensure system has processed locale changes
    }

    /**
     * Gets the list of system-enabled locales.
     * Returns locales in format "en_US", "it_IT", etc.
     */
    private fun getSystemEnabledLocales(): Set<String> {
        val locales = mutableSetOf<String>()
        try {
            val config = context.resources.configuration
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                // Android N+ (API 24+)
                val localeList = config.locales
                for (i in 0 until localeList.size()) {
                    val locale = localeList[i]
                    val localeStr = formatLocaleStringForSystem(locale)
                    if (localeStr.isNotEmpty()) {
                        locales.add(localeStr)
                    }
                }
            } else {
                // Pre-Android N
                @Suppress("DEPRECATION")
                val locale = config.locale
                val localeStr = formatLocaleStringForSystem(locale)
                if (localeStr.isNotEmpty()) {
                    locales.add(localeStr)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error getting system locales", e)
        }
        return locales
    }

    /**
     * Formats a Locale object to "en_US" format.
     */
    private fun formatLocaleStringForSystem(locale: Locale): String {
        val language = locale.language
        val country = locale.country
        return if (country.isNotEmpty()) {
            "${language}_$country"
        } else {
            language
        }
    }

    private fun getLocaleTagForLanguage(languageCode: String): String {
        val localeMap = mapOf(
            "ru" to "ru_RU",
            "pt" to "pt_PT",
            "de" to "de_DE",
            "da" to "da_DK",
            "no" to "no_NO",
            "nb" to "nb_NO",
            "nn" to "nn_NO",
            "fr" to "fr_FR",
            "es" to "es_ES",
            "pl" to "pl_PL",
            "it" to "it_IT",
            "en" to "en_US"
        )
        return localeMap[languageCode.lowercase()] ?: languageCode
    }

    private fun getSubtypeNameResourceId(languageCode: String): Int {
        val resourceName = "input_method_name_$languageCode"
        return context.resources.getIdentifier(resourceName, "string", context.packageName)
            .takeIf { it != 0 } ?: R.string.input_method_name
    }
}
