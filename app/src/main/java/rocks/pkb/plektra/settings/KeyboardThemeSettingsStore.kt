package rocks.pkb.plektra.settings

import android.content.Context
import android.content.res.Configuration
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import rocks.pkb.plektra.LEGACY_SOFTWARE_THEME_DEFAULT_KEY_HEIGHT
import rocks.pkb.plektra.ePaperKeyboardThemePreset
import rocks.pkb.plektra.toSettingsTheme
import rocks.pkb.plektra.withSoftwareKeyboardDefaults
import rocks.pkb.plektra.SOFTWARE_THEME_DEFAULT_CHROME_CORNER_RADIUS
import rocks.pkb.plektra.SOFTWARE_THEME_DEFAULT_KEY_CORNER_RADIUS
import rocks.pkb.plektra.SOFTWARE_THEME_DEFAULT_KEY_HEIGHT
import rocks.pkb.plektra.SOFTWARE_THEME_DEFAULT_NUMBER_ROW_HEIGHT
import rocks.pkb.plektra.SOFTWARE_THEME_DEFAULT_ROW_GAP
import rocks.pkb.plektra.SOFTWARE_THEME_DEFAULT_SUGGESTIONS_HEIGHT
import rocks.pkb.plektra.SOFTWARE_THEME_DEFAULT_VARIATIONS_HEIGHT
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.SettingsManager.KeyboardThemeDraft
import rocks.pkb.plektra.SettingsManager.KeyboardThemeLayoutOverride
import rocks.pkb.plektra.SettingsManager.KeyboardThemeSettings
import rocks.pkb.plektra.SettingsManager.KeyboardThemeTarget
import rocks.pkb.plektra.SettingsManager.NamedKeyboardTheme
import rocks.pkb.plektra.ThemeTextureModel

/**
 * Owns Keyboard Theme defaults, persistence, system-slot assignment, JSON serialization/import,
 * saved theme library, drafts, layout/locale overrides, and compact software key-height migration.
 */
internal object KeyboardThemeSettingsStore {
    private const val TAG = "KeyboardThemeStore"
    private const val PARSE_CACHE_MAX_ENTRIES = 16

    private val parseCacheLock = Any()

    private data class ThemeParseCacheKey(
        val storageKey: String,
        val target: KeyboardThemeTarget,
        val dark: Boolean?,
        val eInkDefault: Boolean = false,
        val rawStored: String
    )

    private data class OverridesParseCacheKey(
        val storageKey: String,
        val target: KeyboardThemeTarget,
        val rawStored: String
    )

    private val parsedThemeCache = object : LinkedHashMap<ThemeParseCacheKey, KeyboardThemeSettings>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ThemeParseCacheKey, KeyboardThemeSettings>?): Boolean =
            size > PARSE_CACHE_MAX_ENTRIES
    }

    private val parsedOverridesCache = object : LinkedHashMap<OverridesParseCacheKey, List<KeyboardThemeLayoutOverride>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<OverridesParseCacheKey, List<KeyboardThemeLayoutOverride>>?): Boolean =
            size > PARSE_CACHE_MAX_ENTRIES
    }

    fun defaultKeyboardTheme(): KeyboardThemeSettings =
        KeyboardThemeSettings(
            background = 0xFFF2F2F2.toInt(),
            divider = 0xFFB8B8B8.toInt(),
            normalKey = 0xFFFAFAFA.toInt(),
            specialKey = 0xFFDDDDDD.toInt(),
            textAndIcons = 0xFF111111.toInt(),
            ledInactive = 0xFFB0B0B0.toInt(),
            ledActive = 0xFF555555.toInt(),
            ledLocked = 0xFF111111.toInt(),
            accent = 0xFF3F8C96.toInt(),
            cursorSwipe = 0xFF3F8C96.toInt(),
            keyPopup = 0xFFDDDDDD.toInt(),
            keyPopupSelected = 0xFF3F8C96.toInt(),
            suggestion = 0xFFFAFAFA.toInt(),
            statusBarButton = 0xFFDDDDDD.toInt()
        )

    private fun defaultKeyboardTheme(target: KeyboardThemeTarget): KeyboardThemeSettings =
        when (target) {
            KeyboardThemeTarget.HARDWARE -> defaultKeyboardTheme()
            KeyboardThemeTarget.SOFTWARE -> defaultKeyboardTheme().copy(
                keyCornerRadiusRatio = SOFTWARE_THEME_DEFAULT_KEY_CORNER_RADIUS,
                chromeCornerRadiusRatio = SOFTWARE_THEME_DEFAULT_CHROME_CORNER_RADIUS,
                keyHeightScale = SOFTWARE_THEME_DEFAULT_KEY_HEIGHT,
                numberRowHeightScale = SOFTWARE_THEME_DEFAULT_NUMBER_ROW_HEIGHT,
                rowGapScale = SOFTWARE_THEME_DEFAULT_ROW_GAP,
                ortholinear = true,
                showLeds = false,
                suggestionsHeightScale = SOFTWARE_THEME_DEFAULT_SUGGESTIONS_HEIGHT,
                variationsHeightScale = SOFTWARE_THEME_DEFAULT_VARIATIONS_HEIGHT
            )
        }

    private fun defaultSystemKeyboardTheme(target: KeyboardThemeTarget, dark: Boolean): KeyboardThemeSettings {
        val base = if (dark) {
            KeyboardThemeSettings(
                background = 0xFF000000.toInt(),
                divider = 0xFF2C3136.toInt(),
                normalKey = 0xFF15191D.toInt(),
                specialKey = 0xFF2B3138.toInt(),
                textAndIcons = 0xFFEFEFEF.toInt(),
                ledInactive = 0xFF303030.toInt(),
                ledActive = 0xFF6496FF.toInt(),
                ledLocked = 0xFFF76300.toInt(),
                accent = 0xFF6496FF.toInt(),
                cursorSwipe = 0xFF6496FF.toInt(),
                keyPopup = 0xFF2B3138.toInt(),
                keyPopupSelected = 0xFF6496FF.toInt(),
                suggestion = 0xFF15191D.toInt(),
                statusBarButton = 0xFF2B3138.toInt(),
                keyCornerRadiusRatio = 0.10f,
                chromeCornerRadiusRatio = 0.10f
            )
        } else {
            KeyboardThemeSettings(
                background = 0xFFF8FAFC.toInt(),
                divider = 0xFFC7CDD4.toInt(),
                normalKey = 0xFFFFFFFF.toInt(),
                specialKey = 0xFFE0E6EE.toInt(),
                textAndIcons = 0xFF171A1F.toInt(),
                ledInactive = 0xFFD1D5DB.toInt(),
                ledActive = 0xFF276EF1.toInt(),
                ledLocked = 0xFFD65A00.toInt(),
                accent = 0xFF276EF1.toInt(),
                cursorSwipe = 0xFF276EF1.toInt(),
                keyPopup = 0xFFE0E6EE.toInt(),
                keyPopupSelected = 0xFF276EF1.toInt(),
                suggestion = 0xFFFFFFFF.toInt(),
                statusBarButton = 0xFFE0E6EE.toInt(),
                keyCornerRadiusRatio = 0.10f,
                chromeCornerRadiusRatio = 0.10f
            )
        }
        return when (target) {
            KeyboardThemeTarget.HARDWARE -> base
            KeyboardThemeTarget.SOFTWARE -> base.copy(
                keyCornerRadiusRatio = SOFTWARE_THEME_DEFAULT_KEY_CORNER_RADIUS,
                chromeCornerRadiusRatio = SOFTWARE_THEME_DEFAULT_CHROME_CORNER_RADIUS,
                keyHeightScale = SOFTWARE_THEME_DEFAULT_KEY_HEIGHT,
                numberRowHeightScale = SOFTWARE_THEME_DEFAULT_NUMBER_ROW_HEIGHT,
                rowGapScale = SOFTWARE_THEME_DEFAULT_ROW_GAP,
                ortholinear = true,
                showLeds = false,
                suggestionsHeightScale = SOFTWARE_THEME_DEFAULT_SUGGESTIONS_HEIGHT,
                variationsHeightScale = SOFTWARE_THEME_DEFAULT_VARIATIONS_HEIGHT
            )
        }
    }

    fun keyboardThemeKeyForTarget(target: KeyboardThemeTarget): String =
        when (target) {
            KeyboardThemeTarget.HARDWARE -> SettingsManager.KEY_KEYBOARD_THEME_HARDWARE
            KeyboardThemeTarget.SOFTWARE -> SettingsManager.KEY_KEYBOARD_THEME_SOFTWARE
        }

    private fun keyboardThemeAssignmentModeKeyForTarget(target: KeyboardThemeTarget): String =
        when (target) {
            KeyboardThemeTarget.HARDWARE -> SettingsManager.KEY_KEYBOARD_THEME_ASSIGNMENT_MODE_HARDWARE
            KeyboardThemeTarget.SOFTWARE -> SettingsManager.KEY_KEYBOARD_THEME_ASSIGNMENT_MODE_SOFTWARE
        }

    private fun keyboardThemeLightKeyForTarget(target: KeyboardThemeTarget): String =
        when (target) {
            KeyboardThemeTarget.HARDWARE -> SettingsManager.KEY_KEYBOARD_THEME_LIGHT_HARDWARE
            KeyboardThemeTarget.SOFTWARE -> SettingsManager.KEY_KEYBOARD_THEME_LIGHT_SOFTWARE
        }

    private fun keyboardThemeDarkKeyForTarget(target: KeyboardThemeTarget): String =
        when (target) {
            KeyboardThemeTarget.HARDWARE -> SettingsManager.KEY_KEYBOARD_THEME_DARK_HARDWARE
            KeyboardThemeTarget.SOFTWARE -> SettingsManager.KEY_KEYBOARD_THEME_DARK_SOFTWARE
        }

    private fun keyboardThemeLayoutOverridesKeyForTarget(target: KeyboardThemeTarget): String =
        when (target) {
            KeyboardThemeTarget.HARDWARE -> SettingsManager.KEY_KEYBOARD_THEME_LAYOUT_OVERRIDES_HARDWARE
            KeyboardThemeTarget.SOFTWARE -> SettingsManager.KEY_KEYBOARD_THEME_LAYOUT_OVERRIDES_SOFTWARE
        }

    fun isKeyboardThemePreferenceKey(key: String?): Boolean =
        key == SettingsManager.KEY_KEYBOARD_THEME_HARDWARE ||
            key == SettingsManager.KEY_KEYBOARD_THEME_SOFTWARE

    fun getKeyboardThemePreviewViewportScale(context: Context): Float =
        SettingsManager.getPreferences(context)
            .getFloat(
                SettingsManager.KEY_KEYBOARD_THEME_PREVIEW_VIEWPORT_SCALE,
                SettingsManager.KEYBOARD_THEME_PREVIEW_VIEWPORT_SCALE_MIN
            )
            .coerceIn(
                SettingsManager.KEYBOARD_THEME_PREVIEW_VIEWPORT_SCALE_MIN,
                SettingsManager.KEYBOARD_THEME_PREVIEW_VIEWPORT_SCALE_MAX
            )

    fun setKeyboardThemePreviewViewportScale(context: Context, scale: Float) {
        SettingsManager.getPreferences(context).edit()
            .putFloat(
                SettingsManager.KEY_KEYBOARD_THEME_PREVIEW_VIEWPORT_SCALE,
                scale.coerceIn(
                    SettingsManager.KEYBOARD_THEME_PREVIEW_VIEWPORT_SCALE_MIN,
                    SettingsManager.KEYBOARD_THEME_PREVIEW_VIEWPORT_SCALE_MAX
                )
            )
            .apply()
    }

    fun getKeyboardTheme(context: Context, target: KeyboardThemeTarget): KeyboardThemeSettings {
        val key = keyboardThemeKeyForTarget(target)
        val stored = SettingsManager.getPreferences(context).getString(key, null)
            ?: return defaultKeyboardTheme(target)
        val cacheKey = ThemeParseCacheKey(storageKey = key, target = target, dark = null, rawStored = stored)
        synchronized(parseCacheLock) {
            parsedThemeCache[cacheKey]?.let { return it }
        }
        val defaults = defaultKeyboardTheme(target)
        return try {
            keyboardThemeFromJson(JSONObject(stored), defaults).also { parsed ->
                synchronized(parseCacheLock) {
                    parsedThemeCache[cacheKey] = parsed
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "Fehler beim Laden des Keyboard-Themes", error)
            defaults
        }
    }

    fun getKeyboardThemeAssignmentMode(context: Context, target: KeyboardThemeTarget): String {
        val prefs = SettingsManager.getPreferences(context)
        val fallback = if (prefs.contains(keyboardThemeKeyForTarget(target))) {
            SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FIXED
        } else {
            SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FOLLOW_SYSTEM
        }
        val stored = prefs.getString(
            keyboardThemeAssignmentModeKeyForTarget(target),
            fallback
        )
        return if (stored == SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FOLLOW_SYSTEM) {
            SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FOLLOW_SYSTEM
        } else {
            SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FIXED
        }
    }

    fun setKeyboardThemeAssignmentMode(context: Context, target: KeyboardThemeTarget, mode: String) {
        val normalized = if (mode == SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FOLLOW_SYSTEM) {
            SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FOLLOW_SYSTEM
        } else {
            SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FIXED
        }
        SettingsManager.getPreferences(context).edit()
            .putString(keyboardThemeAssignmentModeKeyForTarget(target), normalized)
            .apply()
    }

    private fun shouldUseEInkDefaultForSystemSlot(
        context: Context,
        target: KeyboardThemeTarget
    ): Boolean =
        SettingsManager.isEInkModeActive(context) &&
            !SettingsManager.getPreferences(context).contains(keyboardThemeAssignmentModeKeyForTarget(target))

    private fun defaultSystemKeyboardTheme(
        context: Context,
        target: KeyboardThemeTarget,
        dark: Boolean
    ): KeyboardThemeSettings =
        if (shouldUseEInkDefaultForSystemSlot(context, target)) {
            defaultEInkKeyboardTheme(target)
        } else {
            defaultSystemKeyboardTheme(target, dark)
        }

    fun getKeyboardThemeSystemSlot(
        context: Context,
        target: KeyboardThemeTarget,
        dark: Boolean
    ): KeyboardThemeSettings {
        val key = if (dark) keyboardThemeDarkKeyForTarget(target) else keyboardThemeLightKeyForTarget(target)
        val useEInkDefault = shouldUseEInkDefaultForSystemSlot(context, target)
        val stored = SettingsManager.getPreferences(context).getString(key, null)
            ?: return defaultSystemKeyboardTheme(context, target, dark)
        val cacheKey = ThemeParseCacheKey(
            storageKey = key,
            target = target,
            dark = dark,
            eInkDefault = useEInkDefault,
            rawStored = stored
        )
        synchronized(parseCacheLock) {
            parsedThemeCache[cacheKey]?.let { return it }
        }
        val defaults = defaultSystemKeyboardTheme(context, target, dark)
        return try {
            keyboardThemeFromJson(JSONObject(stored), defaults).also { parsed ->
                synchronized(parseCacheLock) {
                    parsedThemeCache[cacheKey] = parsed
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "Fehler beim Laden des System-Keyboard-Themes", error)
            defaults
        }
    }

    fun setKeyboardThemeSystemSlot(
        context: Context,
        target: KeyboardThemeTarget,
        dark: Boolean,
        theme: KeyboardThemeSettings
    ) {
        val key = if (dark) keyboardThemeDarkKeyForTarget(target) else keyboardThemeLightKeyForTarget(target)
        SettingsManager.getPreferences(context).edit()
            .putString(key, keyboardThemeToJson(theme).toString())
            .apply()
    }

    fun isSystemDarkTheme(context: Context): Boolean {
        val nightModeFlags = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return nightModeFlags == Configuration.UI_MODE_NIGHT_YES
    }

    internal fun defaultEInkKeyboardTheme(target: KeyboardThemeTarget): KeyboardThemeSettings =
        ePaperKeyboardThemePreset().let { preset ->
            when (target) {
                KeyboardThemeTarget.HARDWARE -> preset
                KeyboardThemeTarget.SOFTWARE -> preset.withSoftwareKeyboardDefaults()
            }
        }.toSettingsTheme()

    fun getEffectiveKeyboardTheme(
        context: Context,
        target: KeyboardThemeTarget,
        locale: String? = null,
        layout: String? = null
    ): KeyboardThemeSettings {
        findKeyboardThemeLayoutOverride(context, target, locale, layout)?.let { return it.theme }
        return if (getKeyboardThemeAssignmentMode(context, target) == SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FOLLOW_SYSTEM) {
            getKeyboardThemeSystemSlot(context, target, dark = isSystemDarkTheme(context))
        } else {
            getKeyboardTheme(context, target)
        }
    }

    fun getKeyboardThemeLayoutOverrides(
        context: Context,
        target: KeyboardThemeTarget
    ): List<KeyboardThemeLayoutOverride> {
        val key = keyboardThemeLayoutOverridesKeyForTarget(target)
        val stored = SettingsManager.getPreferences(context).getString(key, null)
            ?: return emptyList()
        val cacheKey = OverridesParseCacheKey(storageKey = key, target = target, rawStored = stored)
        synchronized(parseCacheLock) {
            parsedOverridesCache[cacheKey]?.let { return it }
        }
        val defaults = defaultKeyboardTheme(target)
        return try {
            val array = JSONArray(stored)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val locale = item.optString("locale", "").trim().takeIf { it.isNotBlank() }
                    val layout = item.optString("layout", "").trim().takeIf { it.isNotBlank() }
                    if (locale == null && layout == null) continue
                    val themeObject = item.optJSONObject("theme") ?: continue
                    add(
                        KeyboardThemeLayoutOverride(
                            locale = locale?.let(::normalizeKeyboardThemeOverrideLocale),
                            layout = layout,
                            theme = keyboardThemeFromJson(themeObject, defaults)
                        )
                    )
                }
            }.also { parsed ->
                synchronized(parseCacheLock) {
                    parsedOverridesCache[cacheKey] = parsed
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "Fehler beim Laden der Keyboard-Theme-Overrides", error)
            emptyList()
        }
    }

    fun setKeyboardThemeLayoutOverrides(
        context: Context,
        target: KeyboardThemeTarget,
        overrides: List<KeyboardThemeLayoutOverride>
    ) {
        val array = JSONArray()
        overrides
            .mapNotNull { override ->
                val locale = override.locale?.let(::normalizeKeyboardThemeOverrideLocale)?.takeIf { it.isNotBlank() }
                val layout = override.layout?.trim()?.takeIf { it.isNotBlank() }
                if (locale == null && layout == null) {
                    null
                } else {
                    JSONObject().apply {
                        if (locale != null) put("locale", locale)
                        if (layout != null) put("layout", layout)
                        put("theme", keyboardThemeToJson(override.theme))
                    }
                }
            }
            .forEach { array.put(it) }

        SettingsManager.getPreferences(context).edit()
            .putString(keyboardThemeLayoutOverridesKeyForTarget(target), array.toString())
            .apply()
    }

    fun upsertKeyboardThemeLayoutOverride(
        context: Context,
        target: KeyboardThemeTarget,
        locale: String?,
        layout: String?,
        theme: KeyboardThemeSettings
    ) {
        val normalizedLocale = locale?.let(::normalizeKeyboardThemeOverrideLocale)?.takeIf { it.isNotBlank() }
        val normalizedLayout = layout?.trim()?.takeIf { it.isNotBlank() }
        if (normalizedLocale == null && normalizedLayout == null) return
        val updated = getKeyboardThemeLayoutOverrides(context, target)
            .filterNot { it.locale == normalizedLocale && it.layout == normalizedLayout }
            .toMutableList()
        updated += KeyboardThemeLayoutOverride(normalizedLocale, normalizedLayout, theme)
        setKeyboardThemeLayoutOverrides(context, target, updated)
    }

    fun removeKeyboardThemeLayoutOverride(
        context: Context,
        target: KeyboardThemeTarget,
        locale: String?,
        layout: String?
    ) {
        val normalizedLocale = locale?.let(::normalizeKeyboardThemeOverrideLocale)?.takeIf { it.isNotBlank() }
        val normalizedLayout = layout?.trim()?.takeIf { it.isNotBlank() }
        val updated = getKeyboardThemeLayoutOverrides(context, target)
            .filterNot { it.locale == normalizedLocale && it.layout == normalizedLayout }
        setKeyboardThemeLayoutOverrides(context, target, updated)
    }

    private fun findKeyboardThemeLayoutOverride(
        context: Context,
        target: KeyboardThemeTarget,
        locale: String?,
        layout: String?
    ): KeyboardThemeLayoutOverride? {
        val normalizedLocale = locale?.let(::normalizeKeyboardThemeOverrideLocale)?.takeIf { it.isNotBlank() }
        val normalizedLanguage = normalizedLocale?.substringBefore('-')
        val normalizedLayout = layout?.trim()?.takeIf { it.isNotBlank() }
        return getKeyboardThemeLayoutOverrides(context, target)
            .mapNotNull { override ->
                val score = keyboardThemeOverrideMatchScore(
                    override = override,
                    locale = normalizedLocale,
                    language = normalizedLanguage,
                    layout = normalizedLayout
                )
                score?.let { override to it }
            }
            .maxByOrNull { it.second }
            ?.first
    }

    private fun keyboardThemeOverrideMatchScore(
        override: KeyboardThemeLayoutOverride,
        locale: String?,
        language: String?,
        layout: String?
    ): Int? {
        var score = 0
        override.locale?.let { overrideLocale ->
            val overrideLanguage = overrideLocale.substringBefore('-')
            score += when {
                locale != null && overrideLocale.equals(locale, ignoreCase = true) -> 16
                language != null && overrideLanguage.equals(language, ignoreCase = true) -> 8
                else -> return null
            }
        }
        override.layout?.let { overrideLayout ->
            if (layout == null || !overrideLayout.equals(layout, ignoreCase = true)) return null
            score += 4
        }
        return if (score > 0) score else null
    }

    private fun normalizeKeyboardThemeOverrideLocale(locale: String): String =
        locale.trim().replace('_', '-')

    fun setKeyboardTheme(
        context: Context,
        target: KeyboardThemeTarget,
        theme: KeyboardThemeSettings
    ) {
        val json = keyboardThemeToJson(theme)
        SettingsManager.getPreferences(context).edit()
            .putString(keyboardThemeKeyForTarget(target), json.toString())
            .putString(
                keyboardThemeAssignmentModeKeyForTarget(target),
                SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FIXED
            )
            .apply()
    }

    fun keyboardThemeToJsonString(theme: KeyboardThemeSettings): String =
        keyboardThemeToJson(theme).toString()

    fun keyboardThemeFromJsonString(value: String): KeyboardThemeSettings? {
        return try {
            val json = JSONObject(value)
            if (!hasSupportedKeyboardThemeSchema(json)) return null
            keyboardThemeFromJson(json, defaultKeyboardTheme())
        } catch (error: Exception) {
            Log.e(TAG, "Fehler beim Importieren des Keyboard-Themes", error)
            null
        }
    }

    private fun hasSupportedKeyboardThemeSchema(json: JSONObject): Boolean {
        val requiredIntegerKeys = listOf(
            "background",
            "divider",
            "normal_key",
            "special_key",
            "text_and_icons",
            "led_inactive",
            "led_active",
            "led_locked",
            "accent",
            "cursor_swipe",
            "key_popup",
            "key_popup_selected",
            "suggestion",
            "status_bar_button"
        )
        val requiredFloatKeys = listOf(
            "key_corner_radius_ratio",
            "chrome_corner_radius_ratio",
            "key_height_scale",
            "key_width_scale",
            "row_gap_scale"
        )
        val optionalFloatKeys = listOf(
            "number_row_height_scale",
            "suggestions_height_scale",
            "variations_height_scale"
        )
        val requiredBooleanKeys = listOf(
            "distribute_horizontal_spacing",
            "ortholinear",
            "show_leds"
        )
        val optionalBooleanKeys = listOf(
            "key_popup_attached",
            "key_popup_tail_enabled",
            "key_preview_after_long_press",
            "key_alternates_popup_enabled",
            "led_glow"
        )

        if (!requiredIntegerKeys.all { key -> json.opt(key).isJsonInt() }) return false
        if (!requiredFloatKeys.all { key -> json.opt(key).isFiniteJsonNumber() }) return false
        if (!requiredBooleanKeys.all { key -> json.opt(key) is Boolean }) return false
        if (!optionalFloatKeys.all { key -> !json.has(key) || json.opt(key).isFiniteJsonNumber() }) return false
        if (!optionalBooleanKeys.all { key -> !json.has(key) || json.opt(key) is Boolean }) return false
        return !json.has("key_popup_style") || json.opt("key_popup_style") in setOf(
            SettingsManager.KEYBOARD_THEME_POPUP_STYLE_FLOATING,
            SettingsManager.KEYBOARD_THEME_POPUP_STYLE_CLASSIC
        )
    }

    private fun Any?.isJsonInt(): Boolean {
        val number = this as? Number ?: return false
        val doubleValue = number.toDouble()
        return doubleValue.isFinite() &&
            doubleValue % 1.0 == 0.0 &&
            doubleValue >= Int.MIN_VALUE.toDouble() &&
            doubleValue <= Int.MAX_VALUE.toDouble()
    }

    private fun Any?.isFiniteJsonNumber(): Boolean =
        (this as? Number)?.toDouble()?.isFinite() == true

    fun getSavedKeyboardThemes(context: Context): List<NamedKeyboardTheme> {
        val stored = SettingsManager.getPreferences(context)
            .getString(SettingsManager.KEY_KEYBOARD_THEME_SAVED_THEMES, null)
            ?: return emptyList()
        return try {
            val array = JSONArray(stored)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val name = item.optString("name").trim()
                    val themeObject = item.optJSONObject("theme") ?: continue
                    if (name.isNotEmpty()) {
                        add(NamedKeyboardTheme(name, keyboardThemeFromJson(themeObject, defaultKeyboardTheme())))
                    }
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "Fehler beim Laden gespeicherter Keyboard-Themes", error)
            emptyList()
        }
    }

    fun saveKeyboardTheme(
        context: Context,
        name: String,
        theme: KeyboardThemeSettings
    ) {
        val normalizedName = name.trim().ifEmpty { "Custom" }
        val themes = getSavedKeyboardThemes(context)
            .filterNot { it.name.equals(normalizedName, ignoreCase = true) } +
            NamedKeyboardTheme(normalizedName, theme)
        persistSavedKeyboardThemes(context, themes)
    }

    fun deleteKeyboardTheme(context: Context, name: String) {
        val normalizedName = name.trim()
        if (normalizedName.isEmpty()) return

        val themes = getSavedKeyboardThemes(context)
            .filterNot { it.name.equals(normalizedName, ignoreCase = true) }
        persistSavedKeyboardThemes(context, themes)
    }

    fun getKeyboardThemeDrafts(context: Context): List<KeyboardThemeDraft> {
        val stored = SettingsManager.getPreferences(context)
            .getString(SettingsManager.KEY_KEYBOARD_THEME_DRAFTS, null)
            ?: return emptyList()
        return try {
            val array = JSONArray(stored)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val name = item.optString("name").trim()
                    val themeObject = item.optJSONObject("theme") ?: continue
                    val populatedArray = item.optJSONArray("populated_fields")
                    val populatedFields = buildSet {
                        if (populatedArray != null) {
                            for (fieldIndex in 0 until populatedArray.length()) {
                                populatedArray.optString(fieldIndex).takeIf(String::isNotBlank)?.let(::add)
                            }
                        }
                    }
                    if (name.isNotEmpty()) {
                        add(
                            KeyboardThemeDraft(
                                name = name,
                                theme = keyboardThemeFromJson(themeObject, defaultKeyboardTheme()),
                                populatedFields = populatedFields
                            )
                        )
                    }
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "Fehler beim Laden gespeicherter Keyboard-Theme-Entwürfe", error)
            emptyList()
        }
    }

    fun saveKeyboardThemeDraft(context: Context, draft: KeyboardThemeDraft) {
        val normalizedName = draft.name.trim().ifEmpty { "Untitled theme" }
        val drafts = getKeyboardThemeDrafts(context)
            .filterNot { it.name.equals(normalizedName, ignoreCase = true) } +
            draft.copy(name = normalizedName)
        persistKeyboardThemeDrafts(context, drafts)
    }

    fun deleteKeyboardThemeDraft(context: Context, name: String) {
        val drafts = getKeyboardThemeDrafts(context)
            .filterNot { it.name.equals(name.trim(), ignoreCase = true) }
        persistKeyboardThemeDrafts(context, drafts)
    }

    /**
     * Moves every stored theme that still has the former software key height to the compact
     * default, once. Heights the user set themselves stay untouched.
     */
    fun migrateCompactSoftwareKeyHeightOnce(context: Context) {
        val prefs = SettingsManager.getPreferences(context)
        if (prefs.getBoolean(SettingsManager.KEY_COMPACT_SOFTWARE_KEY_HEIGHT_MIGRATED_V1, false)) return
        val editor = prefs.edit()
        listOf(
            SettingsManager.KEY_KEYBOARD_THEME_HARDWARE,
            SettingsManager.KEY_KEYBOARD_THEME_SOFTWARE,
            SettingsManager.KEY_KEYBOARD_THEME_LIGHT_HARDWARE,
            SettingsManager.KEY_KEYBOARD_THEME_LIGHT_SOFTWARE,
            SettingsManager.KEY_KEYBOARD_THEME_DARK_HARDWARE,
            SettingsManager.KEY_KEYBOARD_THEME_DARK_SOFTWARE,
            SettingsManager.KEY_KEYBOARD_THEME_SAVED_THEMES,
            SettingsManager.KEY_KEYBOARD_THEME_DRAFTS
        ).forEach { key ->
            prefs.getString(key, null)?.let(::withCompactSoftwareKeyHeight)?.let { editor.putString(key, it) }
        }
        editor.putBoolean(SettingsManager.KEY_COMPACT_SOFTWARE_KEY_HEIGHT_MIGRATED_V1, true).apply()
    }

    /** The stored theme JSON with legacy default key heights replaced, or null when nothing changed. */
    fun withCompactSoftwareKeyHeight(stored: String): String? {
        val root = runCatching { JSONTokener(stored).nextValue() }.getOrNull() ?: return null
        var changed = false
        fun walk(value: Any?) {
            when (value) {
                is JSONObject -> {
                    val height = value.optDouble("key_height_scale", Double.NaN)
                    if (kotlin.math.abs(height - LEGACY_SOFTWARE_THEME_DEFAULT_KEY_HEIGHT) < 1e-4) {
                        value.put("key_height_scale", SOFTWARE_THEME_DEFAULT_KEY_HEIGHT.toDouble())
                        changed = true
                    }
                    value.keys().asSequence().toList().forEach { walk(value.opt(it)) }
                }
                is JSONArray -> for (index in 0 until value.length()) walk(value.opt(index))
            }
        }
        walk(root)
        return if (changed) root.toString() else null
    }

    private fun persistKeyboardThemeDrafts(context: Context, drafts: List<KeyboardThemeDraft>) {
        val array = JSONArray().apply {
            drafts.forEach { draft ->
                put(JSONObject().apply {
                    put("name", draft.name)
                    put("theme", keyboardThemeToJson(draft.theme))
                    put("populated_fields", JSONArray(draft.populatedFields.toList()))
                })
            }
        }
        SettingsManager.getPreferences(context).edit()
            .putString(SettingsManager.KEY_KEYBOARD_THEME_DRAFTS, array.toString())
            .apply()
    }

    private fun persistSavedKeyboardThemes(
        context: Context,
        themes: List<NamedKeyboardTheme>
    ) {
        val array = JSONArray().apply {
            themes.forEach { savedTheme ->
                put(JSONObject().apply {
                    put("name", savedTheme.name)
                    put("theme", keyboardThemeToJson(savedTheme.theme))
                })
            }
        }
        SettingsManager.getPreferences(context).edit()
            .putString(SettingsManager.KEY_KEYBOARD_THEME_SAVED_THEMES, array.toString())
            .apply()
    }

    private fun keyboardThemeFromJson(
        json: JSONObject,
        defaults: KeyboardThemeSettings
    ): KeyboardThemeSettings =
        KeyboardThemeSettings(
            background = json.optInt("background", defaults.background),
            divider = json.optInt("divider", defaults.divider),
            normalKey = json.optInt("normal_key", defaults.normalKey),
            specialKey = json.optInt("special_key", defaults.specialKey),
            textAndIcons = json.optInt("text_and_icons", defaults.textAndIcons),
            ledInactive = json.optInt("led_inactive", defaults.ledInactive),
            ledActive = json.optInt("led_active", defaults.ledActive),
            ledLocked = json.optInt("led_locked", defaults.ledLocked),
            accent = json.optInt("accent", defaults.accent),
            cursorSwipe = json.optInt("cursor_swipe", defaults.cursorSwipe),
            keyPopup = json.optInt("key_popup", defaults.keyPopup),
            keyPopupSelected = json.optInt("key_popup_selected", defaults.keyPopupSelected),
            suggestion = json.optInt("suggestion", defaults.suggestion),
            statusBarButton = json.optInt("status_bar_button", defaults.statusBarButton),
            keyCornerRadiusRatio = json.optDouble("key_corner_radius_ratio", defaults.keyCornerRadiusRatio.toDouble()).toFloat(),
            chromeCornerRadiusRatio = json.optDouble("chrome_corner_radius_ratio", defaults.chromeCornerRadiusRatio.toDouble()).toFloat(),
            keyHeightScale = json.optDouble("key_height_scale", defaults.keyHeightScale.toDouble()).toFloat(),
            numberRowHeightScale = json.optDouble("number_row_height_scale", defaults.numberRowHeightScale.toDouble()).toFloat(),
            keyWidthScale = json.optDouble("key_width_scale", defaults.keyWidthScale.toDouble()).toFloat(),
            rowGapScale = json.optDouble("row_gap_scale", defaults.rowGapScale.toDouble()).toFloat(),
            distributeHorizontalSpacing = json.optBoolean("distribute_horizontal_spacing", defaults.distributeHorizontalSpacing),
            ortholinear = json.optBoolean("ortholinear", defaults.ortholinear),
            showLeds = json.optBoolean("show_leds", defaults.showLeds),
            suggestionsHeightScale = json.optDouble("suggestions_height_scale", defaults.suggestionsHeightScale.toDouble()).toFloat(),
            variationsHeightScale = json.optDouble("variations_height_scale", defaults.variationsHeightScale.toDouble()).toFloat(),
            keyPopupStyle = normalizeKeyboardThemePopupStyle(json.optString("key_popup_style", defaults.keyPopupStyle)),
            keyPopupAttached = json.optBoolean("key_popup_attached", defaults.keyPopupAttached),
            keyPopupTailEnabled = json.optBoolean("key_popup_tail_enabled", defaults.keyPopupTailEnabled),
            keyPreviewAfterLongPress = json.optBoolean("key_preview_after_long_press", defaults.keyPreviewAfterLongPress),
            keyAlternatesPopupEnabled = json.optBoolean("key_alternates_popup_enabled", defaults.keyAlternatesPopupEnabled),
            textures = ThemeTextureModel.decode(json.optJSONObject("textures")),
            ledGlow = json.optBoolean("led_glow", defaults.ledGlow)
        )

    private fun keyboardThemeToJson(theme: KeyboardThemeSettings): JSONObject =
        JSONObject().apply {
            put("background", theme.background)
            put("divider", theme.divider)
            put("normal_key", theme.normalKey)
            put("special_key", theme.specialKey)
            put("text_and_icons", theme.textAndIcons)
            put("led_inactive", theme.ledInactive)
            put("led_active", theme.ledActive)
            put("led_locked", theme.ledLocked)
            put("accent", theme.accent)
            put("cursor_swipe", theme.cursorSwipe)
            put("key_popup", theme.keyPopup)
            put("key_popup_selected", theme.keyPopupSelected)
            put("suggestion", theme.suggestion)
            put("status_bar_button", theme.statusBarButton)
            put("key_corner_radius_ratio", theme.keyCornerRadiusRatio.toDouble())
            put("chrome_corner_radius_ratio", theme.chromeCornerRadiusRatio.toDouble())
            put("key_height_scale", theme.keyHeightScale.toDouble())
            put("number_row_height_scale", theme.numberRowHeightScale.toDouble())
            put("key_width_scale", theme.keyWidthScale.toDouble())
            put("row_gap_scale", theme.rowGapScale.toDouble())
            put("distribute_horizontal_spacing", theme.distributeHorizontalSpacing)
            put("ortholinear", theme.ortholinear)
            put("show_leds", theme.showLeds)
            put("suggestions_height_scale", theme.suggestionsHeightScale.toDouble())
            put("variations_height_scale", theme.variationsHeightScale.toDouble())
            put("key_popup_style", normalizeKeyboardThemePopupStyle(theme.keyPopupStyle))
            put("key_popup_attached", theme.keyPopupAttached)
            put("key_popup_tail_enabled", theme.keyPopupTailEnabled)
            put("key_preview_after_long_press", theme.keyPreviewAfterLongPress)
            put("key_alternates_popup_enabled", theme.keyAlternatesPopupEnabled)
            if (theme.ledGlow) put("led_glow", true)
            if (theme.textures.isNotEmpty()) put("textures", ThemeTextureModel.encode(theme.textures))
        }

    private fun normalizeKeyboardThemePopupStyle(value: String): String =
        when (value) {
            SettingsManager.KEYBOARD_THEME_POPUP_STYLE_CLASSIC -> SettingsManager.KEYBOARD_THEME_POPUP_STYLE_CLASSIC
            else -> SettingsManager.KEYBOARD_THEME_POPUP_STYLE_FLOATING
        }
}
