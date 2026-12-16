package rocks.pkb.plektra

import android.content.Context
import android.content.SharedPreferences
import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.KeyboardAlt
import androidx.compose.material.icons.filled.KeyboardCommandKey
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import rocks.pkb.plektra.data.layout.StandardKeyboardLayout
import rocks.pkb.plektra.inputmethod.DeviceSpecific
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils

private const val EXTERNAL_KEYBOARD_CHILD = "external_keyboard"
private const val MODE_TEST_PAGE = "mode_test"
private const val NATIVE_MAC_APPS_PAGE = "native_mac_apps"

internal fun connectedStandardExternalKeyboards(): List<InputDevice> =
    InputDevice.getDeviceIds().asSequence()
        .mapNotNull(InputDevice::getDevice)
        .filter(DeviceSpecific::isStandardExternalKeyboard)
        .toList()

private fun resolveActivePlektraLayout(context: Context): Pair<String, String> {
    val subtype = context.getSystemService(InputMethodManager::class.java)?.currentInputMethodSubtype
    val layoutId = AdditionalSubtypeUtils.resolveInputStyleLayout(context.assets, context, subtype)
    return layoutId to getLayoutDisplayName(context, layoutId)
}

@Composable
internal fun ExternalKeyboardsSettingsScreen(
    modifier: Modifier = Modifier,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    when (settingsChild(context, EXTERNAL_KEYBOARD_CHILD)) {
        MODE_TEST_PAGE -> {
            KeyboardModeTestScreen(
                modifier = modifier,
                onBack = { context.settingsActivity().finish() }
            )
            return
        }
        NATIVE_MAC_APPS_PAGE -> {
            NativeMacAppsScreen(
                modifier = modifier,
                onBack = { context.settingsActivity().finish() }
            )
            return
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var activeLayout by remember { mutableStateOf(resolveActivePlektraLayout(context)) }
    var shortcuts by remember { mutableStateOf(SettingsManager.macShortcutsEnabled(context)) }
    var layoutShortcuts by remember { mutableStateOf(SettingsManager.externalLayoutShortcutsEnabled(context)) }
    var nativeMacApps by remember { mutableStateOf(SettingsManager.nativeMacApps(context)) }

    DisposableEffect(context) {
        val prefs = SettingsManager.getPreferences(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == SettingsManager.KEY_MAC_SHORTCUTS) {
                shortcuts = SettingsManager.macShortcutsEnabled(context)
            }
            layoutShortcuts = SettingsManager.externalLayoutShortcutsEnabled(context)
            nativeMacApps = SettingsManager.nativeMacApps(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                activeLayout = resolveActivePlektraLayout(context)
                shortcuts = SettingsManager.macShortcutsEnabled(context)
                layoutShortcuts = SettingsManager.externalLayoutShortcutsEnabled(context)
                nativeMacApps = SettingsManager.nativeMacApps(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val (activeLayoutId, activeLayoutName) = activeLayout

    Scaffold(
        topBar = {
            PlektraSettingsHeader(
                title = stringResource(R.string.external_keyboards_title),
                onBack = onBack
            )
        }
    ) { paddingValues ->
        SettingsSectionScrollColumn(
            modifier = modifier
                .fillMaxWidth()
                .padding(paddingValues)
        ) {
            SettingsSectionDivider(stringResource(R.string.external_keyboard_section_layout))
            SettingsNavigationRow(
                icon = Icons.Filled.Language,
                title = stringResource(R.string.external_keyboard_layout_title),
                value = activeLayoutName,
                description = stringResource(
                    if (activeLayoutId == StandardKeyboardLayout.GERMAN_MAC) {
                        R.string.external_keyboard_layout_mac_active
                    } else {
                        R.string.external_keyboard_layout_open_hint
                    }
                ),
                onClick = {
                    openSettingsPage(context, SettingsPage(SettingsDestination.CustomInputStyles))
                }
            )

            SettingsSectionDivider(stringResource(R.string.external_keyboard_section_shortcuts))
            SettingsToggleRow(
                icon = Icons.Filled.KeyboardCommandKey,
                title = stringResource(R.string.mac_shortcuts_title),
                description = stringResource(R.string.mac_shortcuts_summary),
                info = stringResource(R.string.mac_shortcuts_info),
                checked = shortcuts,
                linkId = SettingLinkIds.MAC_SHORTCUTS,
                onCheckedChange = { enabled ->
                    SettingsManager.setMacShortcutsEnabled(context, enabled)
                    shortcuts = enabled
                }
            )
            SettingsNavigationRow(
                icon = Icons.Filled.Apps,
                title = stringResource(R.string.native_mac_apps_title),
                value = if (nativeMacApps.isEmpty()) {
                    stringResource(R.string.keyboard_bar_hidden_apps_summary_none)
                } else {
                    pluralStringResource(
                        R.plurals.keyboard_bar_hidden_apps_summary,
                        nativeMacApps.size,
                        nativeMacApps.size
                    )
                },
                description = stringResource(R.string.native_mac_apps_summary),
                linkId = SettingLinkIds.NATIVE_MAC_APPS,
                onClick = { openSettingsChild(context, EXTERNAL_KEYBOARD_CHILD, NATIVE_MAC_APPS_PAGE) }
            )
            SettingsToggleRow(
                icon = Icons.Filled.Keyboard,
                title = stringResource(R.string.external_layout_shortcuts_title),
                description = stringResource(R.string.external_layout_shortcuts_summary),
                info = stringResource(R.string.external_layout_shortcuts_info),
                checked = layoutShortcuts,
                linkId = SettingLinkIds.EXTERNAL_LAYOUT_SHORTCUTS,
                onCheckedChange = { enabled ->
                    SettingsManager.setExternalLayoutShortcutsEnabled(context, enabled)
                    layoutShortcuts = enabled
                }
            )
            if (BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) {
                ConsentRow(ConsentPurpose.EDITING, SettingLinkIds.MAC_COMMAND_ACCESS, shortcuts)
                ConsentRow(ConsentPurpose.LAUNCHER, SettingLinkIds.LAUNCHER_FILTER,
                    SettingsManager.getQuickLauncherMetaShortcuts(context) ||
                        SettingsManager.getQuickLauncherMetaTap(context))
            }

            SettingsSectionDivider(stringResource(R.string.external_keyboard_section_diagnostics))
            SettingsNavigationRow(
                icon = Icons.Filled.Tune,
                title = stringResource(R.string.mac_test_title),
                description = stringResource(R.string.mac_test_summary),
                linkId = SettingLinkIds.EXTERNAL_KEYBOARD_TEST,
                onClick = { openSettingsChild(context, EXTERNAL_KEYBOARD_CHILD, MODE_TEST_PAGE) }
            )

            SettingsBottomSpacer()
        }
    }
}

// A mode is meaningful only relative to the physical key specified in the prompt.
// A Shift event can still carry the modifier when Android reserves Meta itself.
internal fun detectsMacMode(event: KeyEvent, testingOption: Boolean = false): Boolean? {
    if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0 || event.isCtrlPressed ||
        !DeviceSpecific.isStandardExternalKeyboard(event, "auto")) return null
    if (event.metaState and (KeyEvent.META_ALT_RIGHT_ON or KeyEvent.META_META_RIGHT_ON) != 0) return null
    val isMeta = when (event.keyCode) {
        KeyEvent.KEYCODE_META_LEFT -> true.takeUnless { event.isAltPressed }
        KeyEvent.KEYCODE_ALT_LEFT -> false.takeUnless { event.isMetaPressed }
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> when {
            event.isMetaPressed && !event.isAltPressed -> true
            event.isAltPressed && !event.isMetaPressed -> false
            else -> null
        }
        else -> null
    } ?: return null
    // On dual-mode keyboards, opt/start and cmd/alt trade places between modes.
    return isMeta xor testingOption
}

@Composable
private fun KeyboardModeTestScreen(
    modifier: Modifier = Modifier,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val focus = remember { FocusRequester() }
    var activeLayout by remember { mutableStateOf(resolveActivePlektraLayout(context)) }
    var deviceRevision by remember { mutableStateOf(0) }
    var testingOption by rememberSaveable { mutableStateOf(false) }
    var detectedMac by rememberSaveable(testingOption) { mutableStateOf<Boolean?>(null) }
    var measuredDeviceName by rememberSaveable(testingOption) { mutableStateOf<String?>(null) }
    var showSwitchHelp by rememberSaveable { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                activeLayout = resolveActivePlektraLayout(context)
                deviceRevision += 1
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(context) {
        val inputManager = context.getSystemService(InputManager::class.java)
        val listener = object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(deviceId: Int) { deviceRevision += 1 }
            override fun onInputDeviceRemoved(deviceId: Int) { deviceRevision += 1 }
            override fun onInputDeviceChanged(deviceId: Int) { deviceRevision += 1 }
        }
        inputManager?.registerInputDeviceListener(listener, null)
        onDispose { inputManager?.unregisterInputDeviceListener(listener) }
    }

    val connectedNames = remember(deviceRevision) {
        connectedStandardExternalKeyboards()
            .mapNotNull { it.name?.takeIf(String::isNotBlank) }
            .distinct()
            .joinToString(", ")
    }

    LaunchedEffect(focus, testingOption) { focus.requestFocus() }
    LaunchedEffect(detectedMac) {
        if (detectedMac == false) showSwitchHelp = true
    }

    val (activeLayoutId, activeLayoutName) = activeLayout

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .onPreviewKeyEvent { key ->
                val result = detectsMacMode(key.nativeKeyEvent, testingOption)
                    ?: return@onPreviewKeyEvent false
                detectedMac = result
                measuredDeviceName = InputDevice.getDevice(key.nativeKeyEvent.deviceId)
                    ?.name
                    ?.takeIf(String::isNotBlank)
                true
            },
        topBar = {
            PlektraSettingsHeader(
                title = stringResource(R.string.mac_test_title),
                onBack = onBack
            )
        }
    ) { paddingValues ->
        SettingsSectionScrollColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(paddingValues)
                .focusRequester(focus)
                .focusable()
        ) {
            SettingsCard(modifier = Modifier.padding(top = 8.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.mac_test_layout_label),
                        style = SettingsTypography.subsection(),
                        color = SettingsColors.supportingText()
                    )
                    Text(
                        text = activeLayoutName,
                        style = SettingsTypography.rowTitle(),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(
                            if (activeLayoutId == StandardKeyboardLayout.GERMAN_MAC) {
                                R.string.mac_test_layout_mac_hint
                            } else {
                                R.string.mac_test_layout_other_hint
                            }
                        ),
                        style = SettingsTypography.rowDescription(),
                        color = SettingsColors.supportingText()
                    )
                }

                HorizontalDivider(color = SettingsColors.sectionDivider().copy(alpha = 0.72f))

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.mac_test_hardware_label),
                        style = SettingsTypography.subsection(),
                        color = SettingsColors.supportingText()
                    )
                    val (statusIcon, statusTint, statusTitle, statusDetail) = when (detectedMac) {
                        true -> Quad(
                            Icons.Filled.CheckCircle,
                            SettingsColors.value(),
                            stringResource(R.string.mac_test_mac),
                            measuredDeviceName?.let { stringResource(R.string.mac_test_mac_detail_device, it) }
                                ?: stringResource(R.string.mac_test_mac_detail)
                        )
                        false -> Quad(
                            Icons.Filled.Info,
                            MaterialTheme.colorScheme.onSurface,
                            stringResource(R.string.mac_test_pc),
                            measuredDeviceName?.let { stringResource(R.string.mac_test_pc_detail_device, it) }
                                ?: stringResource(R.string.mac_test_pc_detail)
                        )
                        null -> Quad(
                            Icons.Filled.KeyboardAlt,
                            SettingsColors.supportingText(),
                            stringResource(R.string.mac_test_unknown),
                            if (connectedNames.isNotEmpty()) {
                                stringResource(R.string.mac_test_waiting_connected, connectedNames)
                            } else {
                                stringResource(R.string.mac_test_waiting_disconnected)
                            }
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = statusIcon,
                            contentDescription = null,
                            tint = statusTint,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = statusTitle,
                            style = SettingsTypography.rowTitle(),
                            color = if (detectedMac == true) SettingsColors.value() else MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Text(
                        text = statusDetail,
                        style = SettingsTypography.rowDescription(),
                        color = SettingsColors.supportingText()
                    )
                }
            }

            SettingsSectionDivider(stringResource(R.string.mac_test_section_keys))
            SettingsSupportingText(
                stringResource(if (testingOption) R.string.mac_test_option_prompt else R.string.mac_test_prompt)
            )
            Column(Modifier.fillMaxWidth().selectableGroup()) {
                SettingsRadioChoice(
                    label = stringResource(R.string.mac_test_key_command_title),
                    description = stringResource(R.string.mac_test_key_command_description),
                    selected = !testingOption,
                    onSelect = {
                        testingOption = false
                        focus.requestFocus()
                    }
                )
                SettingsRadioChoice(
                    label = stringResource(R.string.mac_test_key_option_title),
                    description = stringResource(R.string.mac_test_key_option_description),
                    selected = testingOption,
                    onSelect = {
                        testingOption = true
                        focus.requestFocus()
                    }
                )
            }

            SettingsSectionDivider(
                label = stringResource(R.string.mac_test_switch_section),
                expanded = showSwitchHelp,
                onExpandedChange = {
                    showSwitchHelp = it
                    focus.requestFocus()
                }
            )
            if (showSwitchHelp) {
                SettingsCard {
                    Text(
                        text = stringResource(R.string.mac_test_switch_intro),
                        style = SettingsTypography.rowDescription(),
                        color = SettingsColors.supportingText()
                    )
                    SwitchComboRow(
                        label = stringResource(R.string.mac_test_switch_mac_label),
                        keys = stringResource(R.string.mac_test_switch_mac_keys)
                    )
                    HorizontalDivider(color = SettingsColors.sectionDivider().copy(alpha = 0.5f))
                    SwitchComboRow(
                        label = stringResource(R.string.mac_test_switch_pc_label),
                        keys = stringResource(R.string.mac_test_switch_pc_keys)
                    )
                    Text(
                        text = stringResource(R.string.mac_test_switch_after),
                        style = SettingsTypography.rowDescription(),
                        color = SettingsColors.supportingText()
                    )
                }
            }

            SettingsNavigationRow(
                icon = Icons.Filled.Language,
                title = stringResource(R.string.custom_input_styles_title),
                description = stringResource(R.string.mac_test_open_layouts_summary),
                onClick = {
                    openSettingsPage(context, SettingsPage(SettingsDestination.CustomInputStyles))
                }
            )

            SettingsBottomSpacer()
        }
    }
}

@Composable
private fun SwitchComboRow(label: String, keys: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = SettingsTypography.rowTitle(),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        SettingsValueText(value = keys)
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
