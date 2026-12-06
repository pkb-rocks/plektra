package rocks.pkb.plektra

import android.content.Context
import android.util.Log
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Language
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.WindowInsets
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils.localeString
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import rocks.pkb.plektra.inputmethod.AutoCorrector
import rocks.pkb.plektra.R
import java.util.Locale
import android.widget.Toast

/**
 * Gets language codes from all enabled IME subtypes.
 * Returns a set of language codes (e.g., "it", "en", "fr").
 */
private fun getImeSubtypeLanguageCodes(context: Context): Set<String> {
    return try {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            ?: return emptySet()

        val imeInfo = imm.enabledInputMethodList.find {
            it.packageName == ImeIdentity.packageName &&
                it.serviceName == ImeIdentity.serviceClassName
        } ?: return emptySet()

        val enabledSubtypes = imm.getEnabledInputMethodSubtypeList(imeInfo, true)
        enabledSubtypes.mapNotNull { subtype ->
            val localeString = subtype.localeString()
            if (!localeString.isNullOrEmpty()) {
                try {
                    val locale = java.util.Locale.forLanguageTag(localeString.replace("_", "-"))
                    locale.language.lowercase()
                } catch (_: Exception) {
                    // Fallback: first segment before underscore
                    localeString.split("_").firstOrNull()?.lowercase()
                }
            } else {
                null
            }
        }.toSet()
    } catch (e: Exception) {
        Log.e("AutoCorrectSettings", "Error getting IME subtype language codes", e)
        emptySet()
    }
}

@Composable
private fun LanguageItem(
    languageCode: String,
    languageName: String,
    isSystemLanguage: Boolean,
    isEnabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit = {}
) {
    val isRicettePlektra = languageCode == "x-plektra"
    val showToggle = true

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .clickable { onEdit() }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Language,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(24.dp)
            )
            Column(
                modifier = Modifier
                    .weight(1f)
            ) {
                Text(
                    text = languageName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
                if (isSystemLanguage) {
                    Text(
                        text = stringResource(R.string.auto_correct_system_language),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
                if (isRicettePlektra) {
                    Text(
                        text = stringResource(R.string.auto_correct_ricette_plektra_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onEdit) {
                    Text(stringResource(R.string.auto_correct_edit))
                }
                if (showToggle) {
                    Switch(
                        checked = isEnabled,
                        onCheckedChange = onToggle,
                        modifier = Modifier.semantics { contentDescription = languageName }
                    )
                }
            }
        }
    }
}

private fun getLanguageDisplayName(context: Context, languageCode: String): String {
    // Special case for Ricette Plektra
    if (languageCode == "x-plektra") {
        return context.getString(R.string.auto_correct_ricette_plektra_name)
    }

    // First try to get saved name from JSON
    val savedName = SettingsManager.getCustomLanguageName(context, languageCode)
    if (savedName != null) {
        return savedName
    }

    // For standard languages, use simple locale display name (without "Plektra")
    val standardLanguages = mapOf(
        "en" to "English",
        "it" to "Italiano",
        "fr" to "Français",
        "de" to "Deutsch",
        "pl" to "Polski",
        "es" to "Español"
    )

    if (languageCode in standardLanguages) {
        return standardLanguages[languageCode]!!
    }

    // If no saved name and not standard, use name generated from locale
    return try {
        val locale = Locale.forLanguageTag(languageCode)
        locale.getDisplayLanguage(locale).replaceFirstChar {
            if (it.isLowerCase()) it.titlecase(locale) else it.toString()
        }
    } catch (e: Exception) {
        languageCode.uppercase()
    }
}

/**
 * Screen for managing auto-correction settings.
 * Allows enabling/disabling languages for auto-correction.
 */
@Composable
fun AutoCorrectSettingsScreen(
    modifier: Modifier = Modifier,
    onBack: () -> Unit,
    onEditLanguage: (String) -> Unit = {}
) {
    val context = LocalContext.current

    // Load available languages (updatable)
    var allLanguages by remember {
        mutableStateOf(AutoCorrector.getAllAvailableLanguages().toList())
    }
    val systemLocale = remember {
        context.applicationContext.resources.configuration.locales[0].language.lowercase()
    }

    // Load whether rule sets follow the active languages or use an explicit selection
    var followActiveLanguages by remember {
        mutableStateOf(!SettingsManager.hasExplicitAutoCorrectEnabledLanguages(context))
    }
    var enabledLanguages by remember {
        mutableStateOf(
            if (SettingsManager.hasExplicitAutoCorrectEnabledLanguages(context)) {
                SettingsManager.getAutoCorrectEnabledLanguages(context)
            } else {
                emptySet()
            }
        )
    }

    DisposableEffect(context) {
        val prefs = SettingsManager.getPreferences(context)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            val explicit = SettingsManager.hasExplicitAutoCorrectEnabledLanguages(context)
            followActiveLanguages = !explicit
            enabledLanguages = if (explicit) {
                SettingsManager.getAutoCorrectEnabledLanguages(context)
            } else {
                emptySet()
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    // Load corrections when screen is opened to ensure languages are available
    LaunchedEffect(Unit) {
        try {
            val assets = context.assets
            AutoCorrector.loadCorrections(assets, context)

            // Languages from corrections
            val correctionLanguages = AutoCorrector.getAllAvailableLanguages().toSet()

            // Languages from IME subtypes
            val imeLanguages = getImeSubtypeLanguageCodes(context)

            // Combine, ensure x-plektra present if available, and sort
            val combined = (correctionLanguages + imeLanguages).toSet()
            allLanguages = combined.sorted()
        } catch (e: Exception) {
            android.util.Log.e("AutoCorrectSettings", "Error loading corrections", e)
        }
    }

    // Helper to determine if a language is explicitly pinned as enabled
    fun isLanguageEnabled(locale: String): Boolean {
        return !followActiveLanguages && enabledLanguages.contains(locale)
    }

    fun setFollowActiveLanguages(enabled: Boolean) {
        if (enabled) {
            followActiveLanguages = true
            enabledLanguages = emptySet()
            SettingsManager.setAutoCorrectEnabledLanguages(context, emptySet())
        } else {
            val initial = SettingsManager.getAutoCorrectEnabledLanguages(context)
                .ifEmpty { setOf("x-plektra") }
            followActiveLanguages = false
            enabledLanguages = initial
            SettingsManager.setAutoCorrectEnabledLanguages(context, initial)
        }
    }

    // Helper to handle language toggle
    fun toggleLanguage(locale: String, currentEnabled: Boolean) {
        if (!currentEnabled) {
            val newSet = if (followActiveLanguages) {
                setOf(locale)
            } else {
                enabledLanguages + locale
            }
            followActiveLanguages = false
            enabledLanguages = newSet
            SettingsManager.setAutoCorrectEnabledLanguages(context, newSet)
        } else {
            if (enabledLanguages.size <= 1) {
                Toast.makeText(
                    context,
                    context.getString(R.string.auto_correct_at_least_one_language_required),
                    Toast.LENGTH_SHORT
                ).show()
                return
            }

            val newSet = enabledLanguages - locale
            enabledLanguages = newSet
            SettingsManager.setAutoCorrectEnabledLanguages(context, newSet)
        }
    }

    // Handle system back button

    Scaffold(
        topBar = {
            PlektraSettingsHeader(title = stringResource(R.string.auto_correct_settings_title), onBack = onBack)
        }
        ) { paddingValues ->
            AnimatedContent(
                targetState = Unit,
                transitionSpec = {
                    fadeIn(animationSpec = tween(300)) togetherWith fadeOut(animationSpec = tween(300))
                },
                label = "auto_correct_settings_animation"
            ) {
                Column(
                    modifier = modifier
                        .fillMaxWidth()
                        .padding(paddingValues)
                        .verticalScroll(rememberScrollState())
                ) {
                    // Description section
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            Text(
                                text = stringResource(R.string.auto_correct_settings_description),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    SettingsToggleRow(
                        title = stringResource(R.string.auto_correct_follow_active_languages_title),
                        description = stringResource(R.string.auto_correct_follow_active_languages_description),
                        icon = Icons.Filled.Language,
                        checked = followActiveLanguages,
                        alwaysInlineDescription = true,
                        onCheckedChange = { enabled ->
                            setFollowActiveLanguages(enabled)
                        }
                    )

                    // System language (always at top)
                    if (allLanguages.contains(systemLocale)) {
                        val systemEnabled = isLanguageEnabled(systemLocale)
                        LanguageItem(
                            languageCode = systemLocale,
                            languageName = getLanguageDisplayName(context, systemLocale),
                            isSystemLanguage = true,
                            isEnabled = systemEnabled,
                            onToggle = { enabled ->
                                toggleLanguage(systemLocale, systemEnabled)
                            },
                            onEdit = {
                                onEditLanguage(systemLocale)
                            }
                        )
                    }

                    // Ricette Plektra (shown after system language)
                    LanguageItem(
                        languageCode = "x-plektra",
                        languageName = getLanguageDisplayName(context, "x-plektra"),
                        isSystemLanguage = false,
                        isEnabled = isLanguageEnabled("x-plektra"),
                        onToggle = { enabled ->
                            toggleLanguage("x-plektra", isLanguageEnabled("x-plektra"))
                        },
                        onEdit = {
                            onEditLanguage("x-plektra")
                        }
                    )

                    // Other available languages (excluding x-plektra)
                    val otherLanguages = allLanguages.filter { it != systemLocale && it != "x-plektra" }.sorted()

                    if (otherLanguages.isNotEmpty()) {
                        // Header for other languages
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 16.dp),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                Text(
                                    text = stringResource(R.string.auto_correct_other_languages),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        otherLanguages.forEach { locale ->
                            val localeEnabled = isLanguageEnabled(locale)
                            LanguageItem(
                                languageCode = locale,
                                languageName = getLanguageDisplayName(context, locale),
                                isSystemLanguage = false,
                                isEnabled = localeEnabled,
                                onToggle = { enabled ->
                                    toggleLanguage(locale, localeEnabled)
                                },
                                onEdit = {
                                    onEditLanguage(locale)
                                }
                            )
                        }
                    }

                    // Section for custom languages (if present)
                    // Filter only languages that are not standard and not already shown above (excluding x-plektra)
                    val customLanguages = AutoCorrector.getCustomLanguages()
                        .filter { it != systemLocale && it !in otherLanguages && it != "x-plektra" }
                    if (customLanguages.isNotEmpty()) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 16.dp),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                Text(
                                    text = stringResource(R.string.auto_correct_custom_languages),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        customLanguages.forEach { locale ->
                            val localeEnabled = isLanguageEnabled(locale)
                            LanguageItem(
                                languageCode = locale,
                                languageName = getLanguageDisplayName(context, locale),
                                isSystemLanguage = false,
                                isEnabled = localeEnabled,
                                onToggle = { enabled ->
                                    toggleLanguage(locale, localeEnabled)
                                },
                                onEdit = {
                                    onEditLanguage(locale)
                                }
                            )
                        }
                    }
                }
            }
        }
}
