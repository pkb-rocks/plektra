package rocks.pkb.plektra

import android.content.Context
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.*
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import rocks.pkb.plektra.R
import rocks.pkb.plektra.inputmethod.StatusBarController
import kotlinx.coroutines.launch

/**
 * Screen for customizing SYM mappings.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SymCustomizationScreen(
    modifier: Modifier = Modifier,
    initialPage: Int = 0,
    initialKeyCode: Int? = null,
    openInitialPicker: Boolean = false,
    returnAfterInitialPicker: Boolean = false,
    onInitialPickerClosed: () -> Unit = {},
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val screenScrollState = rememberScrollState()

    var symEditShortcuts by remember {
        mutableStateOf(SettingsManager.getSymEditShortcutsEnabled(context))
    }
    // Load saved auto-close SYM value
    var symAutoClose by remember {
        mutableStateOf(SettingsManager.getSymAutoClose(context))
    }
    var symAutoCloseOnTouch by remember {
        mutableStateOf(SettingsManager.getSymAutoCloseOnTouch(context))
    }
    var emojiPickerExpandedHeight by remember {
        mutableStateOf(SettingsManager.getEmojiPickerExpandedHeight(context))
    }
    var emojiPickerStaysOpen by remember {
        mutableStateOf(SettingsManager.getEmojiPickerStaysOpen(context))
    }

    val titan2LayoutEnabled = remember {
        SettingsManager.isTitan2LayoutEnabled(context)
    }

    // Load SYM pages configuration (enabled pages + order)
    var symPagesConfig by remember {
        mutableStateOf(SettingsManager.getSymPagesConfig(context))
    }
    fun persistSymPagesConfig(config: SymPagesConfig) {
        symPagesConfig = config
        SettingsManager.setSymPagesConfig(context, config)
    }
    val normalizedSymPageOrder = symPagesConfig.normalizedOrder()
    val haptics = LocalHapticFeedback.current
    val reducedMotion = rememberReducedMotion()
    var movedPage by remember { mutableStateOf<String?>(null) }
    var moveNumber by remember { mutableIntStateOf(0) }
    LaunchedEffect(moveNumber) {
        if (movedPage != null) {
            kotlinx.coroutines.delay(660)
            movedPage = null
        }
    }
    fun movePageOrderItem(fromIndex: Int, toIndex: Int) {
        val mutable = normalizedSymPageOrder.toMutableList()
        if (fromIndex !in mutable.indices || toIndex !in mutable.indices || fromIndex == toIndex) {
            return
        }
        val moved = mutable.removeAt(fromIndex)
        mutable.add(toIndex, moved)
        movedPage = moved
        moveNumber++
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        persistSymPagesConfig(symPagesConfig.copy(symPageOrder = mutable))
    }
    fun symPageTitle(pageId: String): String = when (pageId) {
        SymPagesConfig.PAGE_DEVICE -> context.getString(R.string.sym_cycle_device_layer)
        SymPagesConfig.PAGE_EMOJI -> context.getString(R.string.sym_cycle_emoji_layer)
        SymPagesConfig.PAGE_SYMBOLS -> context.getString(R.string.sym_cycle_symbols_layer)
        SymPagesConfig.PAGE_CLIPBOARD -> context.getString(R.string.sym_cycle_clipboard_panel)
        SymPagesConfig.PAGE_EMOJI_PICKER -> context.getString(R.string.sym_cycle_emoji_picker_panel)
        else -> pageId
    }
    fun setPageEnabled(pageId: String, enabled: Boolean) {
        persistSymPagesConfig(
            when (pageId) {
                SymPagesConfig.PAGE_DEVICE -> symPagesConfig.copy(deviceEnabled = enabled)
                SymPagesConfig.PAGE_EMOJI -> symPagesConfig.copy(emojiEnabled = enabled)
                SymPagesConfig.PAGE_SYMBOLS -> symPagesConfig.copy(symbolsEnabled = enabled)
                SymPagesConfig.PAGE_CLIPBOARD -> symPagesConfig.copy(clipboardEnabled = enabled)
                SymPagesConfig.PAGE_EMOJI_PICKER -> symPagesConfig.copy(emojiPickerEnabled = enabled)
                else -> symPagesConfig
            }
        )
    }
    // Selected tab (0 = Emoji, 1 = Characters)
    var selectedTab by remember {
        mutableStateOf(if (initialPage == 2) 1 else 0)
    }
    var editingLayerPage by remember {
        mutableStateOf(settingsChild(context, "sym_editor")?.toIntOrNull() ?: initialPage.takeIf { it == 1 || it == 2 })
    }
    val settingHighlight = LocalSettingHighlightId.current
    LaunchedEffect(settingHighlight) {
        if (settingHighlight?.startsWith("sym.") == true) editingLayerPage = null
    }


    // Helper to load mappings from JSON
    fun loadMappingsFromJson(filePath: String): Map<Int, String> {
        return try {
            val inputStream = context.assets.open(filePath)
            val jsonString = inputStream.bufferedReader().use { it.readText() }
            val jsonObject = org.json.JSONObject(jsonString)
            val mappingsObject = jsonObject.getJSONObject("mappings")
            val keyCodeMap = mapOf(
                "KEYCODE_Q" to KeyEvent.KEYCODE_Q, "KEYCODE_W" to KeyEvent.KEYCODE_W,
                "KEYCODE_E" to KeyEvent.KEYCODE_E, "KEYCODE_R" to KeyEvent.KEYCODE_R,
                "KEYCODE_T" to KeyEvent.KEYCODE_T, "KEYCODE_Y" to KeyEvent.KEYCODE_Y,
                "KEYCODE_U" to KeyEvent.KEYCODE_U, "KEYCODE_I" to KeyEvent.KEYCODE_I,
                "KEYCODE_O" to KeyEvent.KEYCODE_O, "KEYCODE_P" to KeyEvent.KEYCODE_P,
                "KEYCODE_A" to KeyEvent.KEYCODE_A, "KEYCODE_S" to KeyEvent.KEYCODE_S,
                "KEYCODE_D" to KeyEvent.KEYCODE_D, "KEYCODE_F" to KeyEvent.KEYCODE_F,
                "KEYCODE_G" to KeyEvent.KEYCODE_G, "KEYCODE_H" to KeyEvent.KEYCODE_H,
                "KEYCODE_J" to KeyEvent.KEYCODE_J, "KEYCODE_K" to KeyEvent.KEYCODE_K,
                "KEYCODE_L" to KeyEvent.KEYCODE_L, "KEYCODE_Z" to KeyEvent.KEYCODE_Z,
                "KEYCODE_X" to KeyEvent.KEYCODE_X, "KEYCODE_C" to KeyEvent.KEYCODE_C,
                "KEYCODE_V" to KeyEvent.KEYCODE_V, "KEYCODE_B" to KeyEvent.KEYCODE_B,
                "KEYCODE_N" to KeyEvent.KEYCODE_N, "KEYCODE_M" to KeyEvent.KEYCODE_M, "KEYCODE_0" to KeyEvent.KEYCODE_0, "KEYCODE_GRAVE" to KeyEvent.KEYCODE_GRAVE
            )
            val result = mutableMapOf<Int, String>()
            val keys = mappingsObject.keys()
            while (keys.hasNext()) {
                val keyName = keys.next()
                val keyCode = keyCodeMap[keyName]
                val content = mappingsObject.getString(keyName)
                if (keyCode != null) {
                    result[keyCode] = content
                }
            }
            result
        } catch (e: Exception) {
            emptyMap<Int, String>()
        }
    }

    // Load default mappings for page 1 (emoji)
    val defaultMappingsPage1 = remember {
        loadMappingsFromJson("common/sym/sym_key_mappings.json")
    }

    // Load default mappings for page 2 (characters)
    val defaultMappingsPage2 = remember {
        loadMappingsFromJson("common/sym/sym_key_mappings_page2.json")
    }

    // Load custom mappings or fallback to defaults for page 1
    var symMappingsPage1 by remember {
        mutableStateOf(
            SettingsManager.getSymMappings(context).takeIf { it.isNotEmpty() }
                ?: defaultMappingsPage1
        )
    }

    // Load custom mappings or fallback to defaults for page 2
    var symMappingsPage2 by remember {
        mutableStateOf(
            SettingsManager.getSymMappingsPage2(context).takeIf { it.isNotEmpty() }
                ?: defaultMappingsPage2
        )
    }

    // State for picker dialogs
    var showEmojiPicker by remember { mutableStateOf(false) }
    var showCharacterPicker by remember { mutableStateOf(false) }
    var selectedKeyCode by remember { mutableStateOf<Int?>(null) }
    var initialPickerHandled by remember { mutableStateOf(false) }
    var initialPickerActive by remember { mutableStateOf(false) }

    // State for reset confirmation dialog
    var showResetConfirmDialog by remember { mutableStateOf(false) }
    var resetPage by remember { mutableStateOf<Int?>(null) } // 1 for page1, 2 for page2

    // Note: System back button is handled by Activity.onBackPressedDispatcher
    // to follow Android history. This BackHandler is removed to allow default behavior.

    // Helper function to convert keycode to letter
    fun getLetterFromKeyCode(keyCode: Int): String {
        return when (keyCode) {
            KeyEvent.KEYCODE_Q -> "Q"
            KeyEvent.KEYCODE_W -> "W"
            KeyEvent.KEYCODE_E -> "E"
            KeyEvent.KEYCODE_R -> "R"
            KeyEvent.KEYCODE_T -> "T"
            KeyEvent.KEYCODE_Y -> "Y"
            KeyEvent.KEYCODE_U -> "U"
            KeyEvent.KEYCODE_I -> "I"
            KeyEvent.KEYCODE_O -> "O"
            KeyEvent.KEYCODE_P -> "P"
            KeyEvent.KEYCODE_A -> "A"
            KeyEvent.KEYCODE_S -> "S"
            KeyEvent.KEYCODE_D -> "D"
            KeyEvent.KEYCODE_F -> "F"
            KeyEvent.KEYCODE_G -> "G"
            KeyEvent.KEYCODE_H -> "H"
            KeyEvent.KEYCODE_J -> "J"
            KeyEvent.KEYCODE_K -> "K"
            KeyEvent.KEYCODE_L -> "L"
            KeyEvent.KEYCODE_Z -> "Z"
            KeyEvent.KEYCODE_X -> "X"
            KeyEvent.KEYCODE_C -> "C"
            KeyEvent.KEYCODE_V -> "V"
            KeyEvent.KEYCODE_B -> "B"
            KeyEvent.KEYCODE_N -> "N"
            KeyEvent.KEYCODE_M -> "M"
        KeyEvent.KEYCODE_0 -> "0"
        KeyEvent.KEYCODE_GRAVE -> "$"
            else -> "?"
        }
    }

    LaunchedEffect(initialPage, initialKeyCode, openInitialPicker) {
        if (initialPickerHandled) return@LaunchedEffect
        initialPickerHandled = true
        when (initialPage) {
            1 -> selectedTab = 0
            2 -> selectedTab = 1
        }
        val keyCode = initialKeyCode ?: return@LaunchedEffect
        if (!openInitialPicker) return@LaunchedEffect
        selectedKeyCode = keyCode
        initialPickerActive = returnAfterInitialPicker
        if (initialPage == 2) {
            showCharacterPicker = true
        } else {
            showEmojiPicker = true
        }
    }

    Scaffold(
        topBar = {
            PlektraSettingsHeader(
                title = when (editingLayerPage) {
                    1 -> stringResource(R.string.sym_edit_emoji_layer_title)
                    2 -> stringResource(R.string.sym_edit_symbols_layer_title)
                    else -> stringResource(R.string.sym_customize_title)
                },
                onBack = {
                    onBack()
                }
            )
        }
    ) { paddingValues ->
        Column(
            modifier = modifier
                .fillMaxWidth()
                .padding(paddingValues)
                .verticalScroll(screenScrollState),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
        if (editingLayerPage == null) {
        Surface(
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.settingRow("sym.pages").fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Keyboard,
                        contentDescription = null,
                        tint = SettingsColors.icon(),
                        modifier = Modifier.size(24.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.sym_swap_pages_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = stringResource(R.string.sym_swap_pages_description),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                val rowHeight = 56.dp
                val pitch = with(LocalDensity.current) { (rowHeight + 8.dp).toPx() }
                normalizedSymPageOrder.forEachIndexed { index, pageId ->
                    key(pageId) {
                        val active = pageId == movedPage
                        val position by animateFloatAsState(
                            targetValue = index.toFloat(),
                            animationSpec = tween(if (reducedMotion) 0 else 260),
                            label = "SYM order"
                        )
                        val background by animateColorAsState(
                            if (active) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerLow,
                            animationSpec = tween(if (reducedMotion) 0 else if (active) 70 else 220),
                            label = "SYM selection"
                        )
                        val editable = pageId == SymPagesConfig.PAGE_DEVICE ||
                            pageId == SymPagesConfig.PAGE_EMOJI || pageId == SymPagesConfig.PAGE_SYMBOLS
                        val title = symPageTitle(pageId)
                        Surface(
                            modifier = Modifier.fillMaxWidth().height(rowHeight).zIndex(if (active) 1f else 0f)
                                .graphicsLayer { translationY = (position - index) * pitch },
                            color = background,
                            shape = MaterialTheme.shapes.medium
                        ) {
                            Row(
                                Modifier.padding(start = 10.dp, end = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val editLabel = stringResource(R.string.sym_edit_layer_content_description)
                                Row(
                                    modifier = Modifier.weight(1f).fillMaxHeight().then(
                                        if (!editable) Modifier else Modifier.clickable(onClickLabel = editLabel) {
                                            if (pageId == SymPagesConfig.PAGE_DEVICE) {
                                                openSettingEntryByLink(context, SettingLinkIds.DEVICE_SYM_LAYER)
                                            } else {
                                                selectedTab = if (pageId == SymPagesConfig.PAGE_EMOJI) 0 else 1
                                                openSettingsChild(context, "sym_editor", (selectedTab + 1).toString())
                                                coroutineScope.launch { screenScrollState.animateScrollTo(0) }
                                            }
                                        }
                                    ),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(title, modifier = Modifier.weight(1f, fill = false).width(IntrinsicSize.Max),
                                        style = MaterialTheme.typography.labelLarge, maxLines = 2,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                    if (pageId == SymPagesConfig.PAGE_DEVICE) {
                                        val status = FeatureStatus.Construction
                                        Icon(status.icon, stringResource(status.contentDescriptionRes), Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    } else if (editable) {
                                        Icon(Icons.Filled.Edit, null, Modifier.size(14.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                IconButton(onClick = { movePageOrderItem(index, index - 1) }, enabled = index > 0) {
                                    Icon(Icons.Filled.KeyboardArrowUp, stringResource(R.string.sym_move_up) + " " + title)
                                }
                                IconButton(onClick = { movePageOrderItem(index, index + 1) },
                                    enabled = index < normalizedSymPageOrder.lastIndex) {
                                    Icon(Icons.Filled.KeyboardArrowDown, stringResource(R.string.sym_move_down) + " " + title)
                                }
                                Switch(
                                    checked = symPagesConfig.isPageEnabled(pageId),
                                    onCheckedChange = { setPageEnabled(pageId, it) },
                                    modifier = Modifier.semantics { contentDescription = title }
                                )
                            }
                        }
                    }
                }
            }
        }

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    openSettingEntryByLink(context, SettingLinkIds.MODIFIERS_ALT_BINDING)
                }
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(Icons.Filled.Keyboard, null, tint = SettingsColors.icon())
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.alt_binding_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        stringResource(R.string.sym_modifiers_deeplink_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(Icons.AutoMirrored.Filled.ArrowForward, null)
            }
        }

        SettingsSectionDivider(stringResource(R.string.sym_behavior_section_title))

        SettingsToggleRow(
            title = stringResource(R.string.sym_edit_shortcuts_title),
            description = stringResource(R.string.sym_edit_shortcuts_description),
            icon = Icons.Filled.Keyboard,
            checked = symEditShortcuts,
            linkId = "sym.edit_shortcuts",
            onCheckedChange = { enabled ->
                symEditShortcuts = enabled
                SettingsManager.setSymEditShortcutsEnabled(context, enabled)
            }
        )

        SettingsToggleRow(
            title = stringResource(R.string.sym_auto_close_title),
            description = stringResource(R.string.sym_auto_close_description),
            icon = Icons.Filled.Keyboard,
            checked = symAutoClose,
            linkId = "sym.auto_close",
            onCheckedChange = { enabled ->
                symAutoClose = enabled
                SettingsManager.setSymAutoClose(context, enabled)
            }
        )

        SettingsToggleRow(
            title = stringResource(R.string.sym_auto_close_touch_title),
            description = stringResource(R.string.sym_auto_close_touch_description),
            checked = symAutoCloseOnTouch,
            enabled = symAutoClose,
            dependent = true,
            linkId = SettingLinkIds.SYM_AUTO_CLOSE_TOUCH,
            onCheckedChange = { enabled ->
                symAutoCloseOnTouch = enabled
                SettingsManager.setSymAutoCloseOnTouch(context, enabled)
            }
        )

        SettingsToggleRow(
            title = stringResource(R.string.emoji_picker_stays_open_title),
            description = stringResource(R.string.emoji_picker_stays_open_description),
            icon = Icons.Filled.Keyboard,
            checked = emojiPickerStaysOpen,
            linkId = "sym.emoji_picker_stays_open",
            onCheckedChange = { enabled ->
                emojiPickerStaysOpen = enabled
                SettingsManager.setEmojiPickerStaysOpen(context, enabled)
            }
        )

        EmojiPagesSettingsSection()

        SettingsToggleRow(
            title = stringResource(R.string.emoji_picker_expanded_height_title),
            description = stringResource(R.string.emoji_picker_expanded_height_description),
            icon = Icons.Filled.Keyboard,
            checked = emojiPickerExpandedHeight,
            linkId = "sym.emoji_height",
            onCheckedChange = { enabled ->
                emojiPickerExpandedHeight = enabled
                SettingsManager.setEmojiPickerExpandedHeight(context, enabled)
            }
        )
        HorizontalDivider()

        }

        if (editingLayerPage != null) {
        // Customizable keyboard grid - uses the same layout as the real keyboard
        val statusBarController = remember { StatusBarController(context) }
        // With the layer's pages on, Q and P turn them: shown on the grid and explained, their
        // own mappings kept
        val pagedLayer = remember(editingLayerPage) {
            if (editingLayerPage == 2) EmojiPagesSettings.symbolPagesEnabled(context) else EmojiPagesSettings.emojiPagesEnabled(context)
        }
        val navigationKeys = if (pagedLayer) {
            mapOf(
                rocks.pkb.plektra.core.SymPagedLayer.PREVIOUS_KEY to rocks.pkb.plektra.core.SymPagedLayer.PREVIOUS_LABEL,
                rocks.pkb.plektra.core.SymPagedLayer.NEXT_KEY to rocks.pkb.plektra.core.SymPagedLayer.NEXT_LABEL
            )
        } else {
            emptyMap()
        }
        if (pagedLayer) {
            Text(
                text = stringResource(R.string.sym_paged_navigation_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }

        // Show the grid based on the selected tab
        when (editingLayerPage) {
            1 -> {
                // Emoji tab
                key(symMappingsPage1, titan2LayoutEnabled, pagedLayer) {
                    AndroidView(
                        factory = { ctx ->
                            statusBarController.createCustomizableEmojiKeyboard(symMappingsPage1, { keyCode, emoji ->
                                selectedKeyCode = keyCode
                                showEmojiPicker = true
                            }, page = 1, navigationKeys = navigationKeys, onSwap = { from, to ->
                                symMappingsPage1 = swapKeys(symMappingsPage1, from, to)
                                SettingsManager.saveSymMappings(context, symMappingsPage1)
                            })
                        },
                        update = { _ ->
                            // The key(titan2LayoutEnabled) will trigger a full recomposition/re-factory
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            2 -> {
                // Characters tab
                key(symMappingsPage2, titan2LayoutEnabled, pagedLayer) {
                    AndroidView(
                        factory = { ctx ->
                            statusBarController.createCustomizableEmojiKeyboard(symMappingsPage2, { keyCode, character ->
                                selectedKeyCode = keyCode
                                showCharacterPicker = true
                            }, page = 2, navigationKeys = navigationKeys, onSwap = { from, to ->
                                symMappingsPage2 = swapKeys(symMappingsPage2, from, to)
                                SettingsManager.saveSymMappingsPage2(context, symMappingsPage2)
                            })
                        },
                        update = { _ ->
                            // The key(titan2LayoutEnabled) will trigger a full recomposition/re-factory
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Reset button (ripristina predefiniti)
        Button(
            onClick = {
                resetPage = editingLayerPage ?: 1
                showResetConfirmDialog = true
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error
            )
        ) {
            Text(
                stringResource(R.string.sym_reset_to_default),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onError
            )
        }

        }

        // Emoji picker dialog
        if (showEmojiPicker && selectedKeyCode != null) {
            val selectedLetter = getLetterFromKeyCode(selectedKeyCode!!)
            EmojiPickerDialog(
                selectedLetter = selectedLetter,
                onEmojiSelected = { emoji ->
                    symMappingsPage1 = symMappingsPage1.toMutableMap().apply {
                        put(selectedKeyCode!!, emoji)
                    }
                    SettingsManager.saveSymMappings(context, symMappingsPage1)
                    showEmojiPicker = false
                    selectedKeyCode = null
                    if (initialPickerActive) {
                        initialPickerActive = false
                        onInitialPickerClosed()
                    }
                },
                onDismiss = {
                    showEmojiPicker = false
                    selectedKeyCode = null
                    if (initialPickerActive) {
                        initialPickerActive = false
                        onInitialPickerClosed()
                    }
                }
            )
        }

        // Unicode character picker dialog
        if (showCharacterPicker && selectedKeyCode != null) {
            val selectedLetter = getLetterFromKeyCode(selectedKeyCode!!)
            UnicodeCharacterPickerDialog(
                selectedLetter = selectedLetter,
                onCharacterSelected = { character ->
                    val keyCode = selectedKeyCode!!
                    val resolvedCharacter = if (character.isEmpty()) {
                        defaultMappingsPage2[keyCode]
                    } else {
                        character
                    }
                    symMappingsPage2 = symMappingsPage2.toMutableMap().apply {
                        if (resolvedCharacter != null) {
                            put(keyCode, resolvedCharacter)
                        } else {
                            remove(keyCode)
                        }
                    }
                    SettingsManager.saveSymMappingsPage2(context, symMappingsPage2)
                    showCharacterPicker = false
                    selectedKeyCode = null
                    if (initialPickerActive) {
                        initialPickerActive = false
                        onInitialPickerClosed()
                    }
                },
                onDismiss = {
                    showCharacterPicker = false
                    selectedKeyCode = null
                    if (initialPickerActive) {
                        initialPickerActive = false
                        onInitialPickerClosed()
                    }
                }
            )
        }

        // Reset confirmation dialog
        if (showResetConfirmDialog) {
            AlertDialog(
                onDismissRequest = {
                    showResetConfirmDialog = false
                    resetPage = null
                },
                title = {
                    Text(stringResource(R.string.sym_reset_confirm_title))
                },
                text = {
                    Text(stringResource(R.string.sym_reset_confirm_message))
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            when (resetPage) {
                                1 -> {
                                    symMappingsPage1 = defaultMappingsPage1.toMutableMap()
                                    SettingsManager.resetSymMappings(context)
                                }
                                2 -> {
                                    symMappingsPage2 = defaultMappingsPage2.toMutableMap()
                                    SettingsManager.resetSymMappingsPage2(context)
                                }
                            }
                            showResetConfirmDialog = false
                            resetPage = null
                        },
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) {
                        Text(stringResource(R.string.sym_reset_confirm_button))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            showResetConfirmDialog = false
                            resetPage = null
                        }
                    ) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            )
        }
        }
    }
}
