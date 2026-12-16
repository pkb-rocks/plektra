package rocks.pkb.plektra

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import kotlinx.coroutines.launch
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils.localeString
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import rocks.pkb.plektra.data.layout.LayoutFileStore
import rocks.pkb.plektra.data.layout.LayoutMappingRepository
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.core.writeSettingsFileAtomically
import rocks.pkb.plektra.R
import rocks.pkb.plektra.dictionaries.InstalledDictionariesActivity
import java.util.Locale
import android.content.res.AssetManager

/**
 * Data class representing a custom input style entry.
 */
private data class CustomInputStyle(
    val locale: String,
    val layout: String,
    val displayName: String,
    val additionalSuggestionLocales: List<String> = emptyList(),
    val isSystemLocale: Boolean = false,  // True if this is a system-enabled locale
    val isHidden: Boolean = false
)

/**
 * Settings screen for managing custom input styles (additional subtypes).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CustomInputStylesScreen(
    modifier: Modifier = Modifier,
    onBack: () -> Unit
) {
    val context = LocalContext.current

    // Load custom input styles
    var inputStyles by remember {
        migrateLegacyGermanSystemLayoutMapping(context)
        mutableStateOf(loadCustomInputStyles(context))
    }

    // Dialog state
    var showAddDialog by remember { mutableStateOf(false) }
    var deleteConfirmStyle by remember { mutableStateOf<CustomInputStyle?>(null) }
    var editStyle by remember { mutableStateOf<CustomInputStyle?>(null) }
    // Preserve dialog selections across layout screen
    var lastDialogLocale by remember { mutableStateOf<String?>(null) }
    var lastDialogLayout by remember { mutableStateOf<String?>(null) }
    var lastDialogSuggestionLocales by remember { mutableStateOf<List<String>?>(null) }

    // Snackbar host state
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    // Handle system back button

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            PlektraSettingsHeader(title = stringResource(R.string.custom_input_styles_title), onBack = onBack) {
                IconButton(
                    onClick = {
                        context.startActivity(
                            Intent(context, InstalledDictionariesActivity::class.java)
                        )
                    }
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.MenuBook,
                        contentDescription = stringResource(R.string.custom_input_styles_installed_dictionaries)
                    )
                }
                IconButton(
                    onClick = {
                        editStyle = null
                        lastDialogLocale = null
                        lastDialogLayout = null
                        lastDialogSuggestionLocales = null
                        showAddDialog = true
                    }
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = stringResource(R.string.custom_input_styles_add)
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
            contentPadding = PaddingValues(vertical = 8.dp)
        ) {
            item(key = SettingLinkIds.LANGUAGE_MODELS) {
                SettingsNavigationRow(
                    title = stringResource(R.string.installed_dictionaries_tab_models),
                    icon = Icons.Filled.Download,
                    useIconBadge = true,
                    linkId = SettingLinkIds.LANGUAGE_MODELS,
                    onClick = { openSettingEntryByLink(context, SettingLinkIds.LANGUAGE_MODELS) }
                )
            }

            item {
                LanguageLayoutModeCard()
            }

            item {
                LayoutSwitchShortcutsCard()
            }

            item {
                SettingsSectionDivider(stringResource(R.string.custom_input_styles_list_title))
            }

            if (inputStyles.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.custom_input_styles_empty),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                items(inputStyles, key = { "${it.locale}:${it.layout}" }) { style ->
                    CustomInputStyleItem(
                        style = style,
                        onClick = {
                            // Allow editing both custom styles and system locales (locale can't be changed for system locales)
                            editStyle = style
                            showAddDialog = true
                        },
                        onDelete = {
                            // Only allow deleting custom styles, not system locales
                            if (!style.isSystemLocale) {
                                deleteConfirmStyle = style
                            }
                        },
                        onHideSystemLocale = {
                            if (style.isHidden) {
                                SettingsManager.showSystemInputStyle(context, style.locale, style.layout)
                            } else {
                                val visibleCount = inputStyles.count { !it.isHidden }
                                if (visibleCount <= 1) {
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar(
                                            context.getString(R.string.custom_input_styles_cannot_hide_last)
                                        )
                                    }
                                    return@CustomInputStyleItem
                                }
                                SettingsManager.hideSystemInputStyle(context, style.locale, style.layout)
                            }
                            inputStyles = loadCustomInputStyles(context)
                            AdditionalSubtypeUtils.registerAdditionalSubtypes(context.applicationContext)
                        }
                    )
                }
            }
        }
    }

    val layoutPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        result.data?.getStringExtra("locale")?.let { lastDialogLocale = it }
        result.data?.getStringExtra("layout")?.let { lastDialogLayout = it }
        showAddDialog = true
    }

    // Add dialog
    if (showAddDialog) {
        AddCustomInputStyleDialog(
            initialLocale = lastDialogLocale ?: editStyle?.locale,
            initialLayout = lastDialogLayout ?: editStyle?.layout,
            initialSuggestionLocales = lastDialogSuggestionLocales ?: editStyle?.additionalSuggestionLocales ?: emptyList(),
            isSystemLocale = editStyle?.isSystemLocale ?: false,
            onDismiss = {
                showAddDialog = false
                editStyle = null
                lastDialogLocale = null
                lastDialogLayout = null
                lastDialogSuggestionLocales = null
            },
            onOpenLayoutSettings = { locale, layout, additionalSuggestionLocales ->
                // Preserve current selections before opening layout picker
                lastDialogLocale = locale
                lastDialogLayout = layout ?: AdditionalSubtypeUtils.getLayoutForLocale(context.assets, locale, context)
                lastDialogSuggestionLocales = additionalSuggestionLocales
                layoutPicker.launch(Intent(context, KeyboardLayoutActivity::class.java).apply {
                    putExtra("locale", locale)
                    putExtra("layout", lastDialogLayout ?: editStyle?.layout)
                })
                showAddDialog = false
            },
            onSave = { locale, layout, additionalSuggestionLocales ->
                val duplicateErrorMsg = context.getString(R.string.custom_input_styles_duplicate_error)
                val targetOld = editStyle
                val isSystem = targetOld?.isSystemLocale ?: false

                // For system locales, only update the layout mapping, don't modify preferences
                if (isSystem) {
                    updateLocaleLayoutMapping(context, locale, layout)
                    SettingsManager.setAdditionalSuggestionLocalesForInputStyle(
                        context,
                        locale,
                        layout,
                        additionalSuggestionLocales
                    )
                    inputStyles = loadCustomInputStyles(context)
                    showAddDialog = false
                    editStyle = null
                    lastDialogLocale = null
                    lastDialogLayout = null
                    lastDialogSuggestionLocales = null
                    coroutineScope.launch {
                        snackbarHostState.showSnackbar(context.getString(R.string.custom_input_styles_layout_mapping_updated, getLocaleDisplayName(locale), layout))
                    }
                    null
                } else {
                    // For custom styles, update preferences
                    // Guard: prevent duplicate locale+layout (including system entries)
                    val isDuplicateCombo = inputStyles.any { existing ->
                        existing.locale == locale && existing.layout == layout &&
                                // allow same entry when editing without changes
                                (targetOld == null || existing.locale != targetOld.locale || existing.layout != targetOld.layout)
                    }
                    if (isDuplicateCombo) {
                        return@AddCustomInputStyleDialog duplicateErrorMsg
                    }

                    val success = if (targetOld != null) {
                        updateCustomInputStyle(context, targetOld, locale, layout, additionalSuggestionLocales)
                    } else {
                        addCustomInputStyle(context, locale, layout, additionalSuggestionLocales)
                    }

                    if (success) {
                        inputStyles = loadCustomInputStyles(context)
                        showAddDialog = false
                        editStyle = null
                        lastDialogLocale = null
                        lastDialogLayout = null
                        lastDialogSuggestionLocales = null
                        val msg = if (targetOld != null) {
                            context.getString(R.string.custom_input_styles_input_style_updated, getLocaleDisplayName(locale), layout)
                        } else {
                            context.getString(R.string.custom_input_styles_input_style_added, getLocaleDisplayName(locale), layout)
                        }
                        coroutineScope.launch {
                            snackbarHostState.showSnackbar(msg)
                        }
                        null
                    } else {
                        duplicateErrorMsg
                    }
                }
            }
        )
    }

    // Delete confirmation dialog
    deleteConfirmStyle?.let { style ->
        AlertDialog(
            onDismissRequest = { deleteConfirmStyle = null },
            title = { Text(stringResource(R.string.custom_input_styles_delete_confirm_title)) },
            text = { Text(stringResource(R.string.custom_input_styles_delete_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        removeCustomInputStyle(context, style.locale, style.layout)
                        ensureAtLeastOneVisibleInputStyle(context)
                        inputStyles = loadCustomInputStyles(context)
                        deleteConfirmStyle = null
                        // Immediately re-register subtypes to remove deleted one from Android
                        AdditionalSubtypeUtils.registerAdditionalSubtypes(context.applicationContext)
                        coroutineScope.launch {
                            snackbarHostState.showSnackbar(context.getString(R.string.custom_input_styles_input_style_deleted))
                        }
                    }
                ) {
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirmStyle = null }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
}

@Composable
private fun LanguageLayoutModeCard() {
    val context = LocalContext.current
    var automaticLayoutMode by remember {
        mutableStateOf(SettingsManager.isKeyboardLayoutAutoByLocale(context))
    }

    SettingsToggleRow(
        title = stringResource(R.string.keyboard_layout_mode_title),
        description = if (automaticLayoutMode) {
            stringResource(R.string.keyboard_layout_mode_auto_description)
        } else {
            stringResource(R.string.keyboard_layout_mode_manual_description)
        },
        checked = automaticLayoutMode,
        linkId = SettingLinkIds.CUSTOM_INPUT_STYLES_LAYOUT_MODE,
        onCheckedChange = { enabled ->
            automaticLayoutMode = enabled
            SettingsManager.setKeyboardLayoutAutoByLocale(context, enabled)
        }
    )
}

@Composable
private fun LayoutSwitchShortcutsCard() {
    val context = LocalContext.current
    var altShiftLayoutSwitch by remember {
        mutableStateOf(SettingsManager.isAltShiftLayoutSwitchEnabled(context))
    }
    var altEnterLayoutSwitch by remember {
        mutableStateOf(SettingsManager.isAltEnterLayoutSwitchEnabled(context))
    }
    var ctrlSpaceLayoutSwitch by remember {
        mutableStateOf(SettingsManager.isCtrlSpaceLayoutSwitchEnabled(context))
    }
    var altSpacePrevious by remember { mutableStateOf(SettingsManager.isAltSpacePreviousLanguageEnabled(context)) }
    var ctrlLanguagePrevious by remember { mutableStateOf(SettingsManager.isCtrlLanguagePreviousEnabled(context)) }
    DisposableEffect(context) {
        val prefs = SettingsManager.getPreferences(context)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            altSpacePrevious = SettingsManager.isAltSpacePreviousLanguageEnabled(context)
            ctrlLanguagePrevious = SettingsManager.isCtrlLanguagePreviousEnabled(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    var toastOnLayoutSwitch by remember {
        mutableStateOf(SettingsManager.isToastOnLayoutSwitchEnabled(context))
    }

    SettingsSectionDivider(stringResource(R.string.layout_switch_shortcuts_title))
    LayoutSwitchShortcutRow(
        title = stringResource(R.string.alt_shift_layout_switch_title),
        description = stringResource(R.string.alt_shift_layout_switch_description),
        checked = altShiftLayoutSwitch,
        linkId = SettingLinkIds.CUSTOM_INPUT_STYLES_ALT_SHIFT_LAYOUT_SWITCH,
        onCheckedChange = { enabled ->
            altShiftLayoutSwitch = enabled
            SettingsManager.setAltShiftLayoutSwitchEnabled(context, enabled)
        }
    )

    LayoutSwitchShortcutRow(
        title = stringResource(R.string.alt_enter_layout_switch_title),
        description = stringResource(R.string.alt_enter_layout_switch_description),
        checked = altEnterLayoutSwitch,
        linkId = SettingLinkIds.CUSTOM_INPUT_STYLES_ALT_ENTER_LAYOUT_SWITCH,
        onCheckedChange = { enabled ->
            altEnterLayoutSwitch = enabled
            SettingsManager.setAltEnterLayoutSwitchEnabled(context, enabled)
        }
    )

    LayoutSwitchShortcutRow(
        title = stringResource(R.string.ctrl_space_layout_switch_title),
        description = stringResource(R.string.ctrl_space_layout_switch_description),
        checked = ctrlSpaceLayoutSwitch,
        linkId = SettingLinkIds.CUSTOM_INPUT_STYLES_CTRL_SPACE_LAYOUT_SWITCH,
        onCheckedChange = { enabled ->
            ctrlSpaceLayoutSwitch = enabled
            SettingsManager.setCtrlSpaceLayoutSwitchEnabled(context, enabled)
        }
    )

    LayoutSwitchShortcutRow(
        title = stringResource(R.string.alt_space_previous_language_title),
        description = stringResource(R.string.alt_space_previous_language_description),
        checked = altSpacePrevious,
        linkId = "custom_input_styles.alt_space_previous_language",
        onCheckedChange = { enabled -> SettingsManager.setAltSpacePreviousLanguageEnabled(context, enabled) }
    )
    LayoutSwitchShortcutRow(
        title = stringResource(R.string.ctrl_language_previous_title),
        description = stringResource(R.string.ctrl_language_previous_description),
        checked = ctrlLanguagePrevious,
        linkId = "custom_input_styles.ctrl_language_previous",
        onCheckedChange = { enabled -> SettingsManager.setCtrlLanguagePreviousEnabled(context, enabled) }
    )

    LayoutSwitchShortcutRow(
        title = stringResource(R.string.toast_on_layout_switch_title),
        description = stringResource(R.string.toast_on_layout_switch_description),
        checked = toastOnLayoutSwitch,
        linkId = SettingLinkIds.CUSTOM_INPUT_STYLES_LAYOUT_SWITCH_TOAST,
        onCheckedChange = { enabled ->
            toastOnLayoutSwitch = enabled
            SettingsManager.setToastOnLayoutSwitchEnabled(context, enabled)
        }
    )

}

@Composable
private fun LayoutSwitchShortcutRow(
    title: String,
    description: String,
    checked: Boolean,
    linkId: String? = null,
    onCheckedChange: (Boolean) -> Unit
) {
    SettingsToggleRow(title = title, description = description, checked = checked,
        onCheckedChange = onCheckedChange, linkId = linkId)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppLanguageSelectorCard() {
    val context = LocalContext.current
    var selectedTag by remember { mutableStateOf(getCurrentAppLanguageTag(context)) }

    val options = remember {
        listOf(
            null,
            "en",
            "it",
            "de",
            "es",
            "fr",
            "pl",
            "ru",
            "uk",
            "vi",
            "hy"
        )
    }


    val uiLocale = context.resources.configuration.locales[0]
    Column(Modifier.fillMaxWidth().selectableGroup().settingRow(SettingLinkIds.MAIN_APP_LANGUAGE)) {
        options.forEach { tag ->
            val (title, subtitle) = appLanguageChoiceLabels(context, tag, uiLocale)
            SettingsRadioChoice(
                label = title,
                description = subtitle,
                selected = selectedTag == tag,
                leading = { LanguageMark(tag) },
                onSelect = {
                    setApplicationLanguage(context, tag)
                    selectedTag = tag
                }
            )
        }
    }
}

/**
 * Item in the list of custom input styles.
 */
@Composable
private fun CustomInputStyleItem(
    style: CustomInputStyle,
    onClick: () -> Unit,
    onDelete: () -> Unit,
    onHideSystemLocale: () -> Unit
) {
    val context = LocalContext.current
    val revision = rememberDictionaryRevision()
    val missing = remember(style, revision) {
        (listOf(style.locale) + style.additionalSuggestionLocales).filterNot { hasDictionaryForLocale(context, it) }
    }
    val layoutDisplayName = remember(context, style.layout) {
        getLayoutDisplayName(context, style.layout)
    }
    val details = listOfNotNull(
        stringResource(R.string.custom_input_styles_system_badge).takeIf { style.isSystemLocale },
        style.locale
    ).joinToString(" · ")
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        SettingsRow(
            title = getLocaleDisplayName(style.locale),
            value = layoutDisplayName,
            description = details,
            enabled = !style.isHidden,
            trailing = {
                if (!style.isSystemLocale) {
                    IconButton(onClick = onDelete) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = stringResource(R.string.custom_input_styles_delete)
                        )
                    }
                } else {
                    IconButton(onClick = onHideSystemLocale) {
                        Icon(
                            imageVector = if (style.isHidden) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = if (style.isHidden) {
                                stringResource(R.string.custom_input_styles_show_system_locale)
                            } else {
                                stringResource(R.string.custom_input_styles_hide_system_locale)
                            }
                        )
                    }
                }
            }
        )
        if (missing.isNotEmpty()) {
            Text(
                stringResource(R.string.dictionary_pack_missing, missing.joinToString(", ")),
                style = SettingsTypography.rowDescription(),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = SettingsSpace.edge, end = SettingsSpace.edge, bottom = SettingsSpace.rowVertical)
            )
        }
    }
}

/**
 * Dialog for adding a new custom input style or editing an existing one (including system locales).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddCustomInputStyleDialog(
    initialLocale: String? = null,
    initialLayout: String? = null,
    initialSuggestionLocales: List<String> = emptyList(),
    isSystemLocale: Boolean = false,
    onDismiss: () -> Unit,
    onOpenLayoutSettings: (String, String?, List<String>) -> Unit,
    onSave: (String, String, List<String>) -> String?
) {
    val context = LocalContext.current

    var selectedLocale by remember { mutableStateOf<String?>(initialLocale) }
    var showCustomLocaleDialog by remember { mutableStateOf(false) }
    var customLocaleInput by remember { mutableStateOf("") }
    var customLocaleError by remember { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var selectedLayout by remember(initialLocale, initialLayout) {
        mutableStateOf(initialLayout)
    }
    var selectedSuggestionLocales by remember(initialLocale, initialLayout) {
        mutableStateOf(initialSuggestionLocales.map { normalizeLocaleTag(it) }.distinct())
    }

    val dictionariesRevision = rememberDictionaryRevision()
    // Recheck after returning from a dictionary download.
    val hasDictionary = remember(selectedLocale, dictionariesRevision) {
        selectedLocale?.let { hasDictionaryForLocale(context, it) } ?: false
    }

    LaunchedEffect(selectedLocale) {
        saveError = null
        selectedLayout = selectedLocale?.let { locale ->
            if (locale == initialLocale && initialLayout != null) {
                initialLayout
            } else {
                AdditionalSubtypeUtils.getLayoutForLocale(context.assets, locale, context)
            }
        }
    }

    // Input languages can have a bundled layout without a dictionary.
    val availableLocales = remember(dictionariesRevision) {
        getAvailableInputStyleLocales(context)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    when {
                        isSystemLocale -> stringResource(R.string.custom_input_styles_edit_system_locale_title)
                        initialLocale != null -> stringResource(R.string.custom_input_styles_edit_dialog_title)
                        else -> stringResource(R.string.custom_input_styles_add_dialog_title)
                    }
                )
                saveError?.let { message ->
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        shape = MaterialTheme.shapes.small
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Info,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Locale selection (disabled for system locales)
                Text(
                    text = stringResource(R.string.custom_input_styles_select_locale),
                    style = MaterialTheme.typography.labelLarge
                )
                var expandedLocale by remember { mutableStateOf(false) }
                ExposedDropdownMenuBox(
                    expanded = expandedLocale && !isSystemLocale, // Disable expansion for system locales
                    onExpandedChange = { if (!isSystemLocale) expandedLocale = it }
                ) {
                    OutlinedTextField(
                        value = selectedLocale ?: "",
                        onValueChange = {},
                        readOnly = true,
                        enabled = !isSystemLocale, // Disable editing for system locales
                        label = { Text(stringResource(R.string.custom_input_styles_language_label)) },
                        trailingIcon = {
                            if (!isSystemLocale) {
                                ExposedDropdownMenuDefaults.TrailingIcon(expanded = expandedLocale)
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (!isSystemLocale) Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable) else Modifier)
                    )
                    if (!isSystemLocale) {
                        ExposedDropdownMenu(
                            expanded = expandedLocale,
                            onDismissRequest = { expandedLocale = false }
                        ) {
                            availableLocales.forEach { locale ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.custom_input_styles_locale_display, locale, getLocaleDisplayName(locale))) },
                                    onClick = {
                                        selectedLocale = locale
                                        expandedLocale = false
                                    }
                                )
                            }
                            // Add custom locale option
                            DropdownMenuItem(
                                text = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Add,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Text(stringResource(R.string.custom_input_styles_add_custom_locale))
                                    }
                                },
                                onClick = {
                                    expandedLocale = false
                                    showCustomLocaleDialog = true
                                }
                            )
                        }
                    }
                }
                if (isSystemLocale) {
                    Text(
                        text = stringResource(R.string.custom_input_styles_system_locale_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // Warning if locale doesn't have dictionary
                if (selectedLocale != null && !hasDictionary) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = MaterialTheme.shapes.small
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = stringResource(R.string.dictionary_pack_missing_suggestions),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }

                if (selectedLocale != null && !hasDictionary) {
                    TextButton(onClick = {
                        context.startActivity(Intent(context, InstalledDictionariesActivity::class.java))
                    }) { Text(stringResource(R.string.dictionary_download_manage)) }
                }

                // Layout display (clickable to open layout settings)
                if (selectedLocale != null) {
                    Text(
                        text = stringResource(R.string.custom_input_styles_select_layout),
                        style = MaterialTheme.typography.labelLarge
                    )
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onOpenLayoutSettings(selectedLocale!!, selectedLayout, selectedSuggestionLocales)
                            },
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = selectedLayout
                                        ?.let { getLayoutDisplayName(context, it) }
                                        ?: stringResource(R.string.custom_input_styles_default_layout),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = stringResource(R.string.custom_input_styles_change_layout_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    SuggestionDictionariesSelector(
                        primaryLocale = selectedLocale!!,
                        availableLocales = getLocalesWithDictionary(context).sorted(),
                        selectedLocales = selectedSuggestionLocales,
                        onSelectedLocalesChanged = { selectedSuggestionLocales = it }
                    )
                }

            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val locale = selectedLocale
                    val layout = selectedLayout
                    if (locale != null && layout != null) {
                        saveError = onSave(locale, layout, selectedSuggestionLocales)
                    }
                },
                enabled = selectedLocale != null && selectedLayout != null
            ) {
                Text(stringResource(R.string.custom_input_styles_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.custom_input_styles_cancel))
            }
        }
    )

    // Custom locale input dialog
    if (showCustomLocaleDialog) {
        AlertDialog(
            onDismissRequest = {
                showCustomLocaleDialog = false
                customLocaleInput = ""
                customLocaleError = null
            },
            title = { Text(stringResource(R.string.custom_input_styles_custom_locale_title)) },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = customLocaleInput,
                        onValueChange = {
                            customLocaleInput = it.trim()
                            customLocaleError = null
                        },
                        label = { Text(stringResource(R.string.custom_input_styles_custom_locale_label)) },
                        placeholder = { Text(stringResource(R.string.custom_input_styles_custom_locale_placeholder)) },
                        isError = customLocaleError != null,
                        supportingText = {
                            if (customLocaleError != null) {
                                Text(customLocaleError!!, color = MaterialTheme.colorScheme.error)
                            } else {
                                Text(stringResource(R.string.custom_input_styles_custom_locale_hint))
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Uri
                        )
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val localeCode = customLocaleInput.trim()
                        if (localeCode.isEmpty()) {
                            customLocaleError = context.getString(R.string.custom_input_styles_custom_locale_empty_error)
                        } else if (!isValidLocaleCode(localeCode)) {
                            customLocaleError = context.getString(R.string.custom_input_styles_custom_locale_invalid_error)
                        } else {
                            selectedLocale = localeCode
                            showCustomLocaleDialog = false
                            customLocaleInput = ""
                            customLocaleError = null
                        }
                    },
                    enabled = customLocaleInput.isNotBlank()
                ) {
                    Text(stringResource(R.string.custom_input_styles_save))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showCustomLocaleDialog = false
                        customLocaleInput = ""
                        customLocaleError = null
                    }
                ) {
                    Text(stringResource(R.string.custom_input_styles_cancel))
                }
            }
        )
    }
}

@Composable
private fun SuggestionDictionariesSelector(
    primaryLocale: String,
    availableLocales: List<String>,
    selectedLocales: List<String>,
    onSelectedLocalesChanged: (List<String>) -> Unit
) {
    val context = LocalContext.current
    val primaryLanguage = normalizeLocaleTag(primaryLocale).substringBefore('-')
    val candidates = availableLocales
        .map { normalizeLocaleTag(it) }
        .distinct()
        .filter { it.substringBefore('-') != primaryLanguage }
        .sorted()

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = stringResource(R.string.custom_input_styles_suggestion_dictionaries),
            style = MaterialTheme.typography.labelLarge
        )
        Text(
            text = stringResource(
                R.string.custom_input_styles_primary_suggestion_dictionary,
                getLocaleDisplayName(primaryLocale)
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (candidates.isEmpty()) {
            Text(
                text = stringResource(R.string.custom_input_styles_no_extra_suggestion_dictionaries),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return
        }
        candidates.forEach { locale ->
            val checked = selectedLocales.contains(locale)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        onSelectedLocalesChanged(toggleLocale(selectedLocales, locale))
                    }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = getLocaleDisplayName(locale),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Text(
                        text = if (hasDictionaryForLocale(context, locale)) locale else
                            stringResource(R.string.dictionary_pack_missing, locale),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = checked,
                    onCheckedChange = {
                        onSelectedLocalesChanged(toggleLocale(selectedLocales, locale))
                    }
                )
            }
        }
    }
}

private fun toggleLocale(current: List<String>, locale: String): List<String> {
    return if (current.contains(locale)) {
        current.filterNot { it == locale }
    } else {
        (current + locale).distinct()
    }
}

internal fun getLayoutDisplayName(context: Context, layoutName: String): String {
    return LayoutFileStore.getLayoutMetadataFromAssets(context.assets, layoutName)?.name
        ?: LayoutFileStore.getLayoutMetadata(context, layoutName)?.name
        ?: layoutName
}

internal fun getCurrentAppLanguageTag(context: Context): String? {
    return SettingsManager.getAppLanguageTag(context)
}

/** Decorative mark of an app language; regional flags stand for the language's main region. */
@Composable
private fun LanguageMark(tag: String?) {
    val mark = when (tag) {
        null -> "🌐"
        "en" -> "🇬🇧"
        "it" -> "🇮🇹"
        "de" -> "🇩🇪"
        "es" -> "🇪🇸"
        "fr" -> "🇫🇷"
        "pl" -> "🇵🇱"
        "ru" -> "🇷🇺"
        "uk" -> "🇺🇦"
        "vi" -> "🇻🇳"
        "hy" -> "🇦🇲"
        else -> "🌐"
    }
    Text(mark, fontSize = 24.sp)
}

/**
 * Title and subtitle of an app language choice: the language in its own words,
 * then in the current app language. System default names the language it follows.
 */
internal fun appLanguageChoiceLabels(context: Context, tag: String?, uiLocale: Locale): Pair<String, String?> {
    fun nameIn(locale: Locale, display: Locale) =
        locale.getDisplayLanguage(display).replaceFirstChar { it.titlecase(display) }
    if (tag == null) {
        val device = android.content.res.Resources.getSystem().configuration.locales[0]
        return context.getString(R.string.app_language_system_default) to nameIn(device, device)
    }
    val locale = Locale.forLanguageTag(tag)
    val native = nameIn(locale, locale)
    val inUi = nameIn(locale, uiLocale)
    return native to inUi.takeUnless { it.equals(native, ignoreCase = true) }
}

internal fun setApplicationLanguage(context: Context, languageTag: String?) {
    SettingsManager.setAppLanguageTag(context, languageTag)
    context.settingsActivity().recreate()
}

/**
 * Loads custom input styles from preferences and system-enabled locales.
 */
private fun loadCustomInputStyles(context: Context): List<CustomInputStyle> {
    val styles = mutableListOf<CustomInputStyle>()

    // First, add system-enabled locales
    val systemLocales = getSystemEnabledLocales(context)
    systemLocales.forEach { locale ->
        val layout = AdditionalSubtypeUtils.getLayoutForLocale(context.assets, locale, context)
        val isHidden = SettingsManager.isSystemInputStyleHidden(context, locale, layout)
        val displayName = "${getLocaleDisplayName(locale)} - $layout"
        styles.add(
            CustomInputStyle(
                locale,
                layout,
                displayName,
                additionalSuggestionLocales = SettingsManager.getAdditionalSuggestionLocalesForInputStyle(context, locale, layout),
                isSystemLocale = true,
                isHidden = isHidden
            )
        )
    }

    // Then, add custom input styles from preferences
    val prefString = SettingsManager.getCustomInputStyles(context)
    if (prefString.isNotBlank()) {
        val entries = prefString.split(";").map { it.trim() }.filter { it.isNotEmpty() }

        for (entry in entries) {
            val parts = entry.split(":").map { it.trim() }
            if (parts.size >= 2) {
                val locale = parts[0]
                val layout = parts[1]
                val displayName = "${getLocaleDisplayName(locale)} - $layout"
                styles.add(
                    CustomInputStyle(
                        locale,
                        layout,
                        displayName,
                        additionalSuggestionLocales = SettingsManager.getAdditionalSuggestionLocalesForInputStyle(context, locale, layout),
                        isSystemLocale = false
                    )
                )
            }
        }
    }

    // De-duplicate exact locale+layout to avoid LazyColumn key collisions
    val seen = mutableSetOf<String>()
    val uniqueStyles = mutableListOf<CustomInputStyle>()
    styles.forEach { style ->
        val key = "${style.locale}:${style.layout}"
        if (seen.add(key)) {
            uniqueStyles.add(style)
        }
    }

    return uniqueStyles
}

private fun ensureAtLeastOneVisibleInputStyle(context: Context) {
    val systemLocales = getSystemEnabledLocales(context)
    val firstHiddenSystemStyle = systemLocales.firstNotNullOfOrNull { locale ->
        val layout = AdditionalSubtypeUtils.getLayoutForLocale(context.assets, locale, context)
        if (SettingsManager.isSystemInputStyleHidden(context, locale, layout)) {
            locale to layout
        } else {
            null
        }
    }
    val visibleSystemCount = systemLocales.count { locale ->
        val layout = AdditionalSubtypeUtils.getLayoutForLocale(context.assets, locale, context)
        !SettingsManager.isSystemInputStyleHidden(context, locale, layout)
    }
    val visibleCustomCount = SettingsManager.getCustomInputStyles(context)
        .split(";")
        .map { it.trim() }
        .count { it.isNotEmpty() }

    if (visibleSystemCount == 0 && visibleCustomCount == 0 && firstHiddenSystemStyle != null) {
        SettingsManager.showSystemInputStyle(context, firstHiddenSystemStyle.first, firstHiddenSystemStyle.second)
    }
}

internal fun migrateLegacyGermanSystemLayoutMapping(context: Context) {
    val prefs = SettingsManager.getPreferences(context)
    val migrationKey = "legacy_german_qwertz_default_migrated"
    if (prefs.getBoolean(migrationKey, false)) return
    try {
        rocks.pkb.plektra.inputmethod.DirectBootKeyboardConfig.changeSources(context) {
            if (!prefs.getBoolean(migrationKey, false)) {
                val file = java.io.File(context.filesDir, "locale_layout_mapping.json")
                if (file.exists() && file.canRead() && file.canWrite()) {
                    val json = org.json.JSONObject(file.readText())
                    var changed = false
                    listOf("de", "de_DE", "de_AT", "de_CH", "de_LU").forEach { locale ->
                        if (json.optString(locale) == "german_multitap_qwertz") {
                            json.put(locale, "qwertz")
                            changed = true
                        }
                    }
                    if (changed) file.writeSettingsFileAtomically(json.toString(2))
                }
                prefs.edit().putBoolean(migrationKey, true).apply()
            }
        }
    } catch (e: Exception) {
        android.util.Log.w("CustomInputStyles", "Error migrating legacy German layout mapping", e)
    }
}

/**
 * Gets the list of system-enabled locales.
 * Returns locales in format "en_US", "it_IT", etc.
 */
private fun getSystemEnabledLocales(context: Context): List<String> {
    val locales = mutableListOf<String>()

    try {
            val config = context.applicationContext.resources.configuration
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            // Android N+ (API 24+)
            val localeList = config.locales
            for (i in 0 until localeList.size()) {
                val locale = localeList[i]
                val localeStr = formatLocaleString(locale)
                if (localeStr.isNotEmpty() && !locales.contains(localeStr)) {
                    locales.add(localeStr)
                }
            }
        } else {
            // Pre-Android N
            @Suppress("DEPRECATION")
            val locale = config.locale
            val localeStr = formatLocaleString(locale)
            if (localeStr.isNotEmpty()) {
                locales.add(localeStr)
            }
        }
    } catch (e: Exception) {
        android.util.Log.e("CustomInputStyles", "Error getting system locales", e)
    }

    return locales
}

/**
 * Formats a Locale object to "en_US" format.
 */
private fun formatLocaleString(locale: Locale): String {
    val language = locale.language
    val country = locale.country

    return if (country.isNotEmpty()) {
        "${language}_$country"
    } else {
        language
    }
}

/**
 * Adds a custom input style.
 */
private fun addCustomInputStyle(
    context: Context,
    locale: String,
    layout: String,
    additionalSuggestionLocales: List<String>
): Boolean {
    val currentStyles = SettingsManager.getCustomInputStyles(context)
    val entries = if (currentStyles.isBlank()) {
        emptyList()
    } else {
        currentStyles.split(";").map { it.trim() }.filter { it.isNotEmpty() }
    }

    // Check for duplicates
    val newEntry = "$locale:$layout"
    if (entries.any { it.startsWith("$locale:$layout") }) {
        return false
    }

    // Add new entry
    val newStyles = if (entries.isEmpty()) {
        newEntry
    } else {
        "$currentStyles;$newEntry"
    }

    SettingsManager.setCustomInputStyles(context, newStyles)
    SettingsManager.setAdditionalSuggestionLocalesForInputStyle(
        context,
        locale,
        layout,
        additionalSuggestionLocales
    )
    return true
}

/**
 * Updates an existing custom input style entry.
 */
private fun updateCustomInputStyle(
    context: Context,
    oldStyle: CustomInputStyle,
    newLocale: String,
    newLayout: String,
    additionalSuggestionLocales: List<String>
): Boolean {
    val currentStyles = SettingsManager.getCustomInputStyles(context)
    val entries = if (currentStyles.isBlank()) {
        emptyList()
    } else {
        currentStyles.split(";").map { it.trim() }.filter { it.isNotEmpty() }
    }

    val oldKey = "${oldStyle.locale}:${oldStyle.layout}"
    val newKey = "$newLocale:$newLayout"

    // If the new key already exists and it's not the same entry, reject as duplicate
    if (newKey != oldKey && entries.any { it.startsWith(newKey) }) {
        return false
    }

    val updated = entries.map { entry ->
        if (entry.startsWith(oldKey)) newKey else entry
    }

    val newStyles = updated.joinToString(";")
    SettingsManager.setCustomInputStyles(context, newStyles)
    if (oldKey != newKey) {
        SettingsManager.removeAdditionalSuggestionLocalesForInputStyle(context, oldStyle.locale, oldStyle.layout)
    }
    SettingsManager.setAdditionalSuggestionLocalesForInputStyle(
        context,
        newLocale,
        newLayout,
        additionalSuggestionLocales
    )
    return true
}

/**
 * Removes a custom input style.
 */
private fun removeCustomInputStyle(context: Context, locale: String, layout: String) {
    val currentStyles = SettingsManager.getCustomInputStyles(context)
    val entries = currentStyles.split(";").map { it.trim() }.filter { it.isNotEmpty() }
    val filtered = entries.filterNot { it.startsWith("$locale:$layout") }
    val newStyles = filtered.joinToString(";")
    SettingsManager.setCustomInputStyles(context, newStyles)
    SettingsManager.removeAdditionalSuggestionLocalesForInputStyle(context, locale, layout)
}

/**
 * Gets display name for a locale.
 */
private fun getLocaleDisplayName(locale: String): String {
    return try {
        val localeObj = Locale.forLanguageTag(locale.replace('_', '-'))
        localeObj.getDisplayName(Locale.getDefault())
    } catch (e: Exception) {
        locale
    }
}

private fun normalizeLocaleTag(locale: String): String {
    return locale.trim().replace('_', '-')
}

/**
 * Input languages offered in the add dialog: every dictionary locale plus each
 * language with a bundled layout (e.g. Uyghur), which needs no dictionary.
 */
internal fun getAvailableInputStyleLocales(context: Context): List<String> {
    val dictionaryLocales = getLocalesWithDictionary(context)
    val coveredLanguages = dictionaryLocales.map { languageOfLocale(it) }.toSet()
    val layoutLanguages = getBundledLayoutLanguages(context).filterNot { it in coveredLanguages }
    return (dictionaryLocales + layoutLanguages).distinct().sorted()
}

private fun languageOfLocale(locale: String): String =
    normalizeLocaleTag(locale).substringBefore('-').lowercase()

private fun getBundledLayoutLanguages(context: Context): Set<String> = try {
    val json = context.assets.open("common/locale_layout_mapping.json").bufferedReader().use { org.json.JSONObject(it.readText()) }
    json.keys().asSequence().map(::languageOfLocale).filter { it.isNotEmpty() }.toSet()
} catch (e: Exception) {
    android.util.Log.w("CustomInputStyles", "Error reading bundled locale-layout mapping", e)
    emptySet()
}

/** Gets dictionary locales from the catalog, bundled assets and installed packages. */
private fun getLocalesWithDictionary(context: Context): List<String> {
    val localesWithDict = mutableSetOf<String>()
    localesWithDict.addAll(rocks.pkb.plektra.dictionaries.DictionaryRepositoryManager.offlineCatalog(context).items.map { it.languageTag })

    try {
        val assets = context.assets

        // Check serialized dictionaries from assets
        try {
            val serializedFiles = assets.list("common/dictionaries_serialized")
            serializedFiles?.forEach { fileName ->
                if (fileName.endsWith("_base.dict")) {
                    val langCode = fileName.removeSuffix("_base.dict")
                    // Map language code to common locale variants
                    localesWithDict.addAll(getLocaleVariantsForLanguage(langCode))
                }
            }
        } catch (e: Exception) {
            // If serialized directory doesn't exist, continue
        }

        // Check custom/imported serialized dictionaries in app storage
        try {
            val localDir = java.io.File(context.filesDir, "dictionaries_serialized/custom")
            val localFiles = localDir.listFiles { file ->
                file.isFile && file.name.endsWith("_base.dict")
            }
            localFiles?.forEach { file ->
                val langCode = file.name.removeSuffix("_base.dict")
                localesWithDict.addAll(getLocaleVariantsForLanguage(langCode))
            }
        } catch (e: Exception) {
            android.util.Log.w("CustomInputStyles", "Error reading local dictionaries_serialized", e)
        }
    } catch (e: Exception) {
        android.util.Log.e("CustomInputStyles", "Error checking dictionaries", e)
    }

    return localesWithDict.toList()
}

/**
 * Maps a language code (e.g., "en", "it") to locale code.
 * Returns only the base language code without country variants for simplicity.
 * Existing saved locales with country codes (e.g., "it_IT", "it_CH") will still work
 * thanks to getLocaleDisplayName() which handles both formats.
 */
private fun getLocaleVariantsForLanguage(langCode: String): List<String> {
    // Return only the base language code
    return listOf(langCode.lowercase())
}

/**
 * Validates a locale code format.
 * Accepts formats like "en", "en_US", "en-US", etc.
 */
private fun isValidLocaleCode(localeCode: String): Boolean {
    if (localeCode.isEmpty()) return false

    // Basic validation: should contain only letters, numbers, underscores, or hyphens
    // Format: 2-3 letter language code, optionally followed by underscore/hyphen and 2-3 letter country code
    val pattern = "^[a-zA-Z]{2,3}([_-][a-zA-Z]{2,3})?$".toRegex()
    return pattern.matches(localeCode)
}

/**
 * Checks if a dictionary file exists for the given locale.
 * Returns true if a dictionary is found (serialized format).
 */
private fun hasDictionaryForLocale(context: Context, locale: String): Boolean {
    try {
        val assets = context.assets
        val langCode = locale.replace("_", "-").substringBefore("-").lowercase()

        // Check serialized dictionaries from assets
        try {
            val serializedFiles = assets.list("common/dictionaries_serialized")
            serializedFiles?.forEach { fileName ->
                if (fileName == "${langCode}_base.dict") {
                    return true
                }
            }
        } catch (e: Exception) {
            // If serialized directory doesn't exist, continue
        }

        // Check custom/imported serialized dictionaries in app storage
        try {
            val localDir = java.io.File(context.filesDir, "dictionaries_serialized/custom")
            val localFiles = localDir.listFiles { file ->
                file.isFile && file.name == "${langCode}_base.dict"
            }
            if (!localFiles.isNullOrEmpty()) {
                return true
            }
        } catch (e: Exception) {
            android.util.Log.w("CustomInputStyles", "Error checking local dictionaries for locale $locale", e)
        }
    } catch (e: Exception) {
        android.util.Log.e("CustomInputStyles", "Error checking dictionary for locale $locale", e)
    }

    return false
}

/**
 * Updates the locale-layout mapping in the JSON file.
 * Reads from assets first, then merges with custom file, and saves to custom file.
 * If the locale being updated is currently active in the IME, immediately applies the layout change.
 */
internal fun updateLocaleLayoutMapping(context: Context, locale: String, layout: String) {
    try {
        // Read base mapping from assets
        val assets = context.assets
        val baseJsonString = assets.open("common/locale_layout_mapping.json").use { input ->
            input.bufferedReader().use { it.readText() }
        }
        val json = org.json.JSONObject(baseJsonString)

        // Read, merge and write in one change, so a concurrent mapping change or restore is not overwritten.
        rocks.pkb.plektra.inputmethod.DirectBootKeyboardConfig.changeSources(context) {
            // Merge with custom file if it exists
            val customMappingFile = java.io.File(context.filesDir, "locale_layout_mapping.json")
            if (customMappingFile.exists() && customMappingFile.canRead()) {
                try {
                    val customJsonString = customMappingFile.readText()
                    val customJson = org.json.JSONObject(customJsonString)
                    val customKeys = customJson.keys()
                    while (customKeys.hasNext()) {
                        val key = customKeys.next()
                        json.put(key, customJson.getString(key))
                    }
                } catch (e: Exception) {
                    android.util.Log.w("CustomInputStyles", "Error reading custom mapping, using base only", e)
                }
            }

            // Update the locale-layout mapping
            json.put(locale, layout)

            // Save to custom file
            customMappingFile.writeSettingsFileAtomically(json.toString(2))
        }

        android.util.Log.d("CustomInputStyles", "Updated locale-layout mapping: $locale -> $layout")

        // Check if the locale being updated is currently active in the IME
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            val currentSubtype = imm?.currentInputMethodSubtype
            val currentLocale = currentSubtype?.localeString()

            if (currentLocale == locale && SettingsManager.isKeyboardLayoutAutoByLocale(context)) {
                // The locale being updated is currently active, immediately apply the layout change
                android.util.Log.d("CustomInputStyles", "Locale $locale is currently active, applying layout change immediately")
                SettingsManager.notifyKeyboardLayoutAutoMappingUpdated(context)
            }
        } catch (e: Exception) {
            android.util.Log.w("CustomInputStyles", "Error checking current IME locale", e)
        }
    } catch (e: Exception) {
        android.util.Log.e("CustomInputStyles", "Error updating locale-layout mapping", e)
    }
}

@Composable
private fun rememberDictionaryRevision(): Int {
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(owner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) revision++
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    return revision
}
