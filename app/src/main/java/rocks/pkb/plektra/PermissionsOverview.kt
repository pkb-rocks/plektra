package rocks.pkb.plektra

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import rocks.pkb.plektra.training.TypingTrainingReminderPolicy
import rocks.pkb.plektra.update.UpdateReminderInterval
import rocks.pkb.plektra.update.shouldUseGithubUpdateChecks
import rocks.pkb.plektra.inputmethod.NotificationHelper
import rocks.pkb.plektra.inputmethod.speech.SpeechProvider
import rocks.pkb.plektra.inputmethod.speech.SpeechSettings
import rocks.pkb.plektra.share.ShareSettings
import rocks.pkb.plektra.training.TypingTrainingSharing

internal data class PermissionStatus(val title: Int, val status: Int, val target: String)

internal fun offersNotifications(context: Context) =
    shouldUseGithubUpdateChecks(context) || TypingTrainingReminderPolicy.isAvailable()

private fun notificationsEnabled(context: Context) =
    NotificationHelper.hasNotificationPermission(context) &&
        context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true

internal fun permissionStatuses(context: Context) = buildList {
    fun state(granted: Boolean) = if (granted) R.string.consent_allowed else R.string.mac_command_status_off
    fun feature(purpose: ConsentPurpose, target: String, title: Int = purpose.title) {
        val status = when {
            !purpose.granted(context) -> R.string.mac_command_status_off
            purpose.keyFilter && !isClicksLauncherInterceptionEnabled(context) -> R.string.mac_command_status_android_off
            else -> R.string.consent_allowed
        }
        add(PermissionStatus(title, status, target))
    }
    if (BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) {
        feature(ConsentPurpose.EDITING, SettingLinkIds.MAC_COMMAND_ACCESS)
        feature(ConsentPurpose.LAUNCHER, SettingLinkIds.LAUNCHER_FILTER)
        feature(ConsentPurpose.CLICKS, SettingLinkIds.CLICKS_KEY_FILTER)
    }
    for (provider in listOf(SpeechProvider.OPENAI, SpeechProvider.OPENROUTER)) {
        val purpose = requireNotNull(ConsentPurpose.forSpeech(provider))
        if (provider == SpeechSettings.provider(context) || purpose.granted(context)) {
            feature(purpose, purpose.speechLink())
        }
    }
    if (TypingTrainingSharing.isConfigured || ConsentPurpose.TRAINING.granted(context)) {
        feature(ConsentPurpose.TRAINING, "advanced.typing_training", R.string.consent_training)
    }
    add(PermissionStatus(R.string.consent_mic, state(ContextCompat.checkSelfPermission(context,
        Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED), "speech.provider"))
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        add(PermissionStatus(R.string.consent_bluetooth, state(hasClicksBluetoothPermission(context)),
            SettingLinkIds.CLICKS_BLUETOOTH))
    }
    if (offersNotifications(context)) {
        add(PermissionStatus(R.string.consent_notifications, state(notificationsEnabled(context)), SettingLinkIds.NOTIFICATIONS))
    }
    add(PermissionStatus(R.string.consent_overlay, state(Settings.canDrawOverlays(context)), SettingLinkIds.MODIFIERS_CARET_BADGE))
    ShareSettings.storedFolderUri(context)?.let {
        add(PermissionStatus(R.string.share_save_folder_title, state(ShareSettings.hasPersistedWriteAccess(context, it)),
            SettingLinkIds.ADVANCED_SHARE_SAVE_FOLDER))
    }
    val shizuku = resolveShizukuStatus()
    if (shizuku != ShizukuStatus.NotConnected) {
        val target = "hardware.keyboard_backlight_follows_display"
        val id = if (SettingLinkRegistry.byId(target)?.isAvailable(context) == true) target
            else SettingLinkIds.ADVANCED_TRACKPAD_GESTURES
        if (SettingLinkRegistry.byId(id)?.isAvailable(context) == true) {
            add(PermissionStatus(R.string.consent_shizuku, state(shizuku == ShizukuStatus.Connected), id))
        }
    }
}

@Composable
internal fun PermissionsOverview(modifier: Modifier, onBack: () -> Unit) {
    val context = LocalContext.current
    var rows by remember { mutableStateOf(permissionStatuses(context)) }
    RefreshPermissionsOnResume { rows = permissionStatuses(context) }
    Scaffold(topBar = {
        PlektraSettingsHeader(title = stringResource(R.string.consent_overview), onBack = onBack)
    }) { padding ->
        SettingsSectionScrollColumn(modifier.fillMaxWidth().padding(padding)) {
            SettingsSupportingText(stringResource(R.string.consent_overview_summary))
            rows.forEach { row ->
                SettingsNavigationRow(
                    title = stringResource(row.title),
                    value = stringResource(row.status),
                    onClick = { openSettingEntryByLink(context, row.target) }
                )
            }
            SettingsNavigationRow(
                title = stringResource(R.string.consent_android),
                description = stringResource(R.string.consent_android_summary),
                onClick = {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${context.packageName}")))
                }
            )
        }
    }
}

@Composable
internal fun NotificationPermissionRow(
    tutorial: Boolean = false,
    requestPermission: ((String) -> Unit)? = null
) {
    val context = LocalContext.current
    if (tutorial && (!shouldUseGithubUpdateChecks(context) ||
            SettingsManager.getUpdateReminderInterval(context) == UpdateReminderInterval.OFF)) return
    var enabled by remember { mutableStateOf(notificationsEnabled(context)) }
    RefreshPermissionsOnResume { enabled = notificationsEnabled(context) }
    var denied by rememberSaveable { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        denied = !granted
        enabled = notificationsEnabled(context)
    }
    fun manage() {
        if (!denied && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !NotificationHelper.hasNotificationPermission(context)
        ) {
            val permission = Manifest.permission.POST_NOTIFICATIONS
            if (requestPermission == null) request.launch(permission) else requestPermission(permission)
        } else {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }
    }
    if (tutorial) {
        if (!enabled) OutlinedButton(onClick = ::manage, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.consent_update_notifications))
        }
    } else {
        SettingsNavigationRow(
            title = stringResource(R.string.consent_notifications),
            value = stringResource(if (enabled) R.string.consent_allowed else R.string.mac_command_status_off),
            description = stringResource(R.string.consent_notifications_summary),
            linkId = SettingLinkIds.NOTIFICATIONS,
            onClick = ::manage
        )
    }
}
