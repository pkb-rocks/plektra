package rocks.pkb.plektra

import android.content.SharedPreferences
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import rocks.pkb.plektra.SettingsManager.ImeCaptionBarChoice

/**
 * The caption bar choice: automatic, always hide or always show. The automatic value shows its
 * current effect, which follows the preferences and connected input devices while it is shown.
 */
@Composable
internal fun ImeCaptionBarChoiceRow() {
    val context = LocalContext.current
    var choice by remember { mutableStateOf(SettingsManager.getImeCaptionBarChoice(context)) }
    var hiddenAutomatically by remember { mutableStateOf(SettingsManager.hidesImeCaptionBarAutomatically(context)) }
    DisposableEffect(context) {
        fun refresh() {
            choice = SettingsManager.getImeCaptionBarChoice(context)
            hiddenAutomatically = SettingsManager.hidesImeCaptionBarAutomatically(context)
        }
        val preferences = SettingsManager.getPreferences(context)
        val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refresh() }
        val inputManager = context.getSystemService(InputManager::class.java)
        val deviceListener = object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(deviceId: Int) = refresh()
            override fun onInputDeviceRemoved(deviceId: Int) = refresh()
            override fun onInputDeviceChanged(deviceId: Int) = refresh()
        }
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
        inputManager?.registerInputDeviceListener(deviceListener, Handler(Looper.getMainLooper()))
        refresh()
        onDispose {
            preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
            inputManager?.unregisterInputDeviceListener(deviceListener)
        }
    }
    val automaticValue = stringResource(
        if (hiddenAutomatically) R.string.keyboard_bar_ime_caption_bar_automatic_hidden
        else R.string.keyboard_bar_ime_caption_bar_automatic_shown
    )
    val automaticDescription = stringResource(R.string.keyboard_bar_ime_caption_bar_automatic_description)
    val labels = mapOf(
        ImeCaptionBarChoice.AUTOMATIC to automaticValue,
        ImeCaptionBarChoice.HIDE to stringResource(R.string.keyboard_bar_ime_caption_bar_hide),
        ImeCaptionBarChoice.SHOW to stringResource(R.string.keyboard_bar_ime_caption_bar_show)
    )
    SettingsChoiceRow(
        title = stringResource(R.string.keyboard_bar_hide_ime_caption_bar),
        description = stringResource(R.string.keyboard_bar_hide_ime_caption_bar_description),
        selected = choice,
        options = ImeCaptionBarChoice.entries,
        label = { option -> labels.getValue(option) },
        optionDescription = { option -> automaticDescription.takeIf { option == ImeCaptionBarChoice.AUTOMATIC } },
        linkId = SettingLinkIds.KEYBOARD_BAR_HIDE_IME_CAPTION,
        onSelected = { selected ->
            choice = selected
            SettingsManager.setImeCaptionBarChoice(context, selected)
        }
    )
}
