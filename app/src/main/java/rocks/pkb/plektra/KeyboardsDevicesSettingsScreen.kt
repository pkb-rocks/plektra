package rocks.pkb.plektra

import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.KeyEvent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.KeyboardAlt
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import rocks.pkb.plektra.commands.PlektraCommandSource
import rocks.pkb.plektra.data.mappings.KeyMappingLoader
import rocks.pkb.plektra.inputmethod.DeviceSpecific
import rocks.pkb.plektra.inputmethod.SoftwareKeyboardAutoDetector

enum class KeyboardsDevicesDestination { Main, OnScreen, BuiltIn, ExternalKeyboards, PowerKeyboard }

@Composable
fun KeyboardsDevicesSettingsScreen(
    modifier: Modifier = Modifier,
    onBack: () -> Unit,
    onNavModeSettingsClick: (Int?) -> Unit,
    onOpenKeyboardTheme: () -> Unit,
    destination: KeyboardsDevicesDestination,
    onDestinationChange: (KeyboardsDevicesDestination) -> Unit
) {
    when (destination) {
        KeyboardsDevicesDestination.Main -> KeyboardsDevicesMainScreen(
            modifier = modifier,
            onBack = onBack,
            onOnScreen = { onDestinationChange(KeyboardsDevicesDestination.OnScreen) },
            onBuiltIn = { onDestinationChange(KeyboardsDevicesDestination.BuiltIn) },
            onExternalKeyboards = { onDestinationChange(KeyboardsDevicesDestination.ExternalKeyboards) },
            onPowerKeyboard = { onDestinationChange(KeyboardsDevicesDestination.PowerKeyboard) },
            onNavModeSettingsClick = onNavModeSettingsClick
        )
        KeyboardsDevicesDestination.OnScreen -> VirtualKeyboardBehaviorSettingsScreen(
            modifier = modifier,
            onBack = { onDestinationChange(KeyboardsDevicesDestination.Main) },
            onOpenKeyboardTheme = onOpenKeyboardTheme
        )
        KeyboardsDevicesDestination.BuiltIn -> HardwareKeyboardSettingsScreen(
            modifier = modifier,
            onBack = { onDestinationChange(KeyboardsDevicesDestination.Main) }
        )
        KeyboardsDevicesDestination.ExternalKeyboards -> ExternalKeyboardsSettingsScreen(
            modifier = modifier,
            onBack = { onDestinationChange(KeyboardsDevicesDestination.Main) }
        )
        KeyboardsDevicesDestination.PowerKeyboard -> ClicksPowerKeyboardSettingsScreen(
            modifier = modifier,
            onBack = { onDestinationChange(KeyboardsDevicesDestination.Main) }
        )
    }
}

@Composable
private fun KeyboardsDevicesMainScreen(
    modifier: Modifier,
    onBack: () -> Unit,
    onOnScreen: () -> Unit,
    onBuiltIn: () -> Unit,
    onExternalKeyboards: () -> Unit,
    onPowerKeyboard: () -> Unit,
    onNavModeSettingsClick: (Int?) -> Unit
) {
    val context = LocalContext.current
    var configuredMode by remember { mutableStateOf(SettingsManager.getSoftwareKeyboardMode(context)) }
    var effectiveMode by remember { mutableStateOf(SettingsManager.resolveEffectiveSoftwareKeyboardMode(context)) }
    var showToggleToasts by remember { mutableStateOf(SettingsManager.getSoftwareKeyboardModeToggleToastsEnabled(context)) }
    var inputDeviceRevision by remember { mutableStateOf(0) }

    DisposableEffect(context) {
        val prefs = SettingsManager.getPreferences(context)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "software_keyboard_mode" || key == "software_keyboard_mode_runtime_override") {
                configuredMode = SettingsManager.getSoftwareKeyboardMode(context)
                effectiveMode = SettingsManager.resolveEffectiveSoftwareKeyboardMode(context)
            }
            if (key == "software_keyboard_mode_toggle_toasts") {
                showToggleToasts = SettingsManager.getSoftwareKeyboardModeToggleToastsEnabled(context)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    DisposableEffect(context) {
        val inputManager = context.getSystemService(InputManager::class.java)
        val listener = object : InputManager.InputDeviceListener {
            private fun refreshKeyboardState() {
                SoftwareKeyboardAutoDetector.onInputDevicesChanged()
                inputDeviceRevision += 1
                effectiveMode = SettingsManager.resolveEffectiveSoftwareKeyboardMode(context)
            }

            override fun onInputDeviceAdded(deviceId: Int) = refreshKeyboardState()
            override fun onInputDeviceRemoved(deviceId: Int) = refreshKeyboardState()
            override fun onInputDeviceChanged(deviceId: Int) = refreshKeyboardState()
        }
        inputManager.registerInputDeviceListener(listener, null)
        onDispose { inputManager.unregisterInputDeviceListener(listener) }
    }

    val autoEnabled = configuredMode == SettingsManager.SoftwareKeyboardMode.AUTO
    val isVirtual = effectiveMode == SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL
    val runtimeOverride = SettingsManager.getSoftwareKeyboardModeRuntimeOverride(context)
    val clicksDevice = remember(inputDeviceRevision) {
        InputDevice.getDeviceIds().asSequence()
            .mapNotNull(InputDevice::getDevice)
            .firstOrNull(DeviceSpecific::isClicksPowerKeyboard)
    }
    val builtInDetected = remember(inputDeviceRevision) {
        DeviceSpecific.detectedInputProfiles().any {
            it.kind == DeviceSpecific.InputDeviceKind.BUILT_IN
        }
    }
    val externalKeyboards = remember(inputDeviceRevision) {
        connectedStandardExternalKeyboards()
    }
    val shortcutKeyCode = remember {
        KeyMappingLoader.loadCtrlKeyMappings(context.assets, context)
            .entries.firstOrNull { (_, mapping) ->
                mapping.type == "command" &&
                    mapping.value == PlektraCommandSource.COMMAND_TOGGLE_SOFTWARE_KEYBOARD_MODE
            }
            ?.key
    }
    val shortcut = shortcutKeyCode?.let { "Ctrl+${KeyEvent.keyCodeToString(it).removePrefix("KEYCODE_")}" }

    Scaffold(topBar = { PlektraSettingsHeader(stringResource(R.string.keyboards_devices_title), onBack) }) { paddingValues ->
        SettingsSectionScrollColumn(
            modifier = modifier
                .fillMaxWidth()
                .padding(paddingValues)
        ) {
            SettingsSectionDivider(stringResource(R.string.keyboard_switching_section_title))
            SwitchRow(
                title = stringResource(R.string.keyboard_switching_auto_title),
                description = stringResource(R.string.keyboard_switching_auto_description),
                checked = autoEnabled,
                linkId = SettingLinkIds.KEYBOARDS_DEVICES_KEYBOARD_SWITCHING_AUTO,
                onCheckedChange = { enabled ->
                    val newMode = if (enabled) {
                        SettingsManager.SoftwareKeyboardMode.AUTO
                    } else {
                        effectiveMode
                    }
                    SettingsManager.setSoftwareKeyboardMode(context, newMode)
                    configuredMode = newMode
                    effectiveMode = SettingsManager.resolveEffectiveSoftwareKeyboardMode(context)
                }
            )
            InfoRow(
                title = stringResource(R.string.keyboard_switching_current_title),
                description = when {
                    runtimeOverride != null && isVirtual ->
                        stringResource(R.string.keyboard_switching_status_override_virtual)
                    runtimeOverride != null ->
                        stringResource(R.string.keyboard_switching_status_override_hardware)
                    isVirtual && !DeviceSpecific.hasConnectedHardwareKeyboard() -> stringResource(R.string.keyboard_switching_status_no_physical)
                    isVirtual -> stringResource(R.string.keyboard_switching_status_virtual)
                    clicksDevice != null -> stringResource(R.string.keyboard_switching_status_clicks)
                    externalKeyboards.isNotEmpty() -> stringResource(R.string.keyboard_switching_status_external)
                    else -> stringResource(R.string.keyboard_switching_status_built_in)
                },
                value = if (isVirtual) stringResource(R.string.keyboard_source_on_screen) else stringResource(R.string.keyboard_source_physical)
            )
            NavigationRow(
                icon = Icons.Filled.Keyboard,
                title = shortcut?.let { stringResource(R.string.keyboard_switching_override_shortcut, it) }
                    ?: stringResource(R.string.keyboard_switching_shortcut_unassigned),
                description = stringResource(R.string.keyboard_switching_override_description),
                linkId = SettingLinkIds.KEYBOARDS_DEVICES_KEYBOARD_SWITCHING_SHORTCUT,
                onClick = { onNavModeSettingsClick(shortcutKeyCode) }
            )
            SwitchRow(
                title = stringResource(R.string.software_keyboard_mode_toggle_toasts_title),
                description = stringResource(R.string.software_keyboard_mode_toggle_toasts_description),
                checked = showToggleToasts,
                linkId = SettingLinkIds.KEYBOARDS_DEVICES_TOGGLE_TOASTS,
                onCheckedChange = {
                    showToggleToasts = it
                    SettingsManager.setSoftwareKeyboardModeToggleToastsEnabled(context, it)
                }
            )

            SettingsSectionDivider(stringResource(R.string.keyboard_sources_section_title))
            NavigationRow(
                icon = Icons.Filled.Keyboard,
                title = stringResource(R.string.on_screen_keyboard_title),
                description = if (isVirtual) stringResource(R.string.keyboard_source_active) else stringResource(R.string.keyboard_source_standby),
                linkId = SettingLinkIds.KEYBOARDS_DEVICES_ON_SCREEN_KEYBOARD,
                onClick = onOnScreen
            )
            NavigationRow(
                icon = Icons.Filled.PhoneAndroid,
                title = stringResource(R.string.built_in_keyboards_title),
                description = if (builtInDetected) stringResource(R.string.keyboard_source_device_bound_detected) else stringResource(R.string.keyboard_source_device_bound),
                linkId = SettingLinkIds.KEYBOARDS_DEVICES_BUILT_IN_KEYBOARDS,
                onClick = onBuiltIn
            )
            NavigationRow(
                icon = Icons.Filled.KeyboardAlt,
                title = stringResource(R.string.external_keyboards_title),
                description = if (externalKeyboards.isNotEmpty()) {
                    val names = externalKeyboards
                        .mapNotNull { it.name?.takeIf(String::isNotBlank) }
                        .distinct()
                        .joinToString(", ")
                    if (names.isNotEmpty()) {
                        stringResource(R.string.external_keyboard_connected, names)
                    } else {
                        stringResource(R.string.keyboard_switching_status_external)
                    }
                } else {
                    stringResource(R.string.external_keyboard_disconnected)
                },
                linkId = SettingLinkIds.KEYBOARDS_DEVICES_EXTERNAL_KEYBOARDS,
                onClick = onExternalKeyboards
            )
            NavigationRow(
                icon = Icons.Filled.Bluetooth,
                title = stringResource(R.string.keyboard_accessories_title),
                description = if (clicksDevice != null) {
                    val slot = clicksDevice.name.substringAfterLast('-', missingDelimiterValue = "?")
                    stringResource(R.string.keyboard_accessory_clicks_connected, slot)
                } else {
                    stringResource(R.string.keyboard_accessory_clicks_disconnected)
                },
                linkId = SettingLinkIds.KEYBOARDS_DEVICES_KEYBOARD_ACCESSORIES,
                onClick = onPowerKeyboard
            )

            SettingsSectionDivider(stringResource(R.string.hardware_keyboard_custom_profiles_title))
            Text(
                text = stringResource(R.string.keyboard_custom_profiles_binding_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
            )
        }
    }
}

@Composable
private fun NavigationRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    description: String,
    linkId: String? = null,
    onClick: () -> Unit
) {
    SettingsNavigationRow(title = title, description = description, icon = icon, linkId = linkId, onClick = onClick)
}

@Composable
private fun SwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    linkId: String? = null,
    onCheckedChange: (Boolean) -> Unit
) {
    SettingsToggleRow(title = title, description = description, checked = checked,
        onCheckedChange = onCheckedChange, linkId = linkId)
}

@Composable
private fun InfoRow(title: String, description: String, value: String) {
    SettingsRow(title = title, description = description, trailing = { SettingsValueText(value) })
}
