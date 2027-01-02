package rocks.pkb.plektra

import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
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
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.material3.OutlinedButton
import rocks.pkb.plektra.BuildConfig
import rocks.pkb.plektra.R
import rocks.pkb.plektra.backup.BackupManager
import rocks.pkb.plektra.backup.RestoreManager
import rocks.pkb.plektra.backup.RestoreInspectionResult
import rocks.pkb.plektra.clipboard.ClipboardPrivacyPreferences
import androidx.compose.material3.Surface
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import rikka.shizuku.Shizuku
import androidx.compose.runtime.LaunchedEffect
import android.content.pm.PackageManager
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Keyboard

/**
 * Advanced settings screen.
 */
@Composable
fun AdvancedSettingsScreen(
    modifier: Modifier = Modifier,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val prefs = remember { SettingsManager.getPreferences(context) }

    // Store the actual value (3 to 25), but display it inverted in the slider (25 to 3)
    var swipeIncrementalThreshold by remember {
        mutableStateOf(SettingsManager.getSwipeIncrementalThreshold(context))
    }
    var clipboardRetentionTime by remember {
        mutableStateOf(SettingsManager.getClipboardRetentionTime(context))
    }
    var sensitiveClipboardRetentionTime by remember {
        mutableStateOf(SettingsManager.getSensitiveClipboardRetentionTime(context))
    }
    var clipboardFullyMaskSensitive by remember {
        mutableStateOf(ClipboardPrivacyPreferences.isFullyMaskSensitive(context))
    }
    var clipboardDeleteCodeAfterPaste by remember {
        mutableStateOf(ClipboardPrivacyPreferences.isDeleteCodeAfterPaste(context))
    }
    var shizukuStatus by remember { mutableStateOf(ShizukuStatus.NotConnected) }
    var trackpadProvider by remember { mutableStateOf(SettingsManager.getTrackpadProvider(context)) }
    var experimentalCandidatesViewEnabled by remember {
        mutableStateOf(SettingsManager.getExperimentalCandidatesViewEnabled(context))
    }
    var pendingDeviceChangeRestore by remember {
        mutableStateOf<Pair<Uri, RestoreManager.DeviceChange>?>(null)
    }
    // Decided before rememberSettingsChild below writes the extra for a link-opened page.
    val openedAsChild = remember { settingsChild(context, ADVANCED_CHILD_SECTION) != null }
    val currentDestination = remember {
        val name = advancedDestinationNameFor(settingsChild(context, ADVANCED_CHILD_SECTION), settingsLinkId(context))
        // Children copy the intent without its setting-link data, so a destination that
        // came from the link is written back as the child extra they will inherit.
        rememberSettingsChild(context, ADVANCED_CHILD_SECTION, name)
        AdvancedDestination.fromName(name)
    }
    val highlightedSettingId = LocalSettingHighlightId.current
    // Listen to SharedPreferences changes to update UI when values are restored
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                "swipe_incremental_threshold" -> {
                    swipeIncrementalThreshold = SettingsManager.getSwipeIncrementalThreshold(context)
                }
                "clipboard_retention_time" -> {
                    clipboardRetentionTime = SettingsManager.getClipboardRetentionTime(context)
                }
                "sensitive_clipboard_retention_time" -> {
                    sensitiveClipboardRetentionTime = SettingsManager.getSensitiveClipboardRetentionTime(context)
                }
                ClipboardPrivacyPreferences.KEY_FULLY_MASK_SENSITIVE -> {
                    clipboardFullyMaskSensitive = ClipboardPrivacyPreferences.isFullyMaskSensitive(context)
                }
                ClipboardPrivacyPreferences.KEY_DELETE_CODE_AFTER_PASTE -> {
                    clipboardDeleteCodeAfterPaste = ClipboardPrivacyPreferences.isDeleteCodeAfterPaste(context)
                }
                "trackpad_provider" -> {
                    trackpadProvider = SettingsManager.getTrackpadProvider(context)
                }
                "experimental_candidates_view_enabled" -> {
                    experimentalCandidatesViewEnabled = SettingsManager.getExperimentalCandidatesViewEnabled(context)
                }
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    // Check Shizuku connection and authorization status periodically
    LaunchedEffect(Unit) {
        while (true) {
            shizukuStatus = resolveShizukuStatus()
            delay(2000) // Check every 2 seconds
        }
    }

    fun navigateTo(destination: AdvancedDestination) {
        openSettingsChild(context, ADVANCED_CHILD_SECTION, destination.name)
    }
    // A child page is its own Activity; the page root leaves through its caller, which may be a pane.
    fun navigateBack() {
        if (openedAsChild) context.settingsActivity().finish() else onBack()
    }


    fun defaultBackupName(): String {
        val formatter = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
        return "plektra-backup-${formatter.format(Date())}.zip"
    }

    val backupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val result = BackupManager.createBackup(context, uri)
                val message = when (result) {
                    is rocks.pkb.plektra.backup.BackupResult.Success ->
                        context.getString(R.string.backup_completed)
                    is rocks.pkb.plektra.backup.BackupResult.Failure ->
                        context.getString(R.string.backup_failed, result.reason)
                }
                snackbarHostState.showSnackbar(message)
            }
        }
    }

    fun performRestore(uri: Uri, importMode: RestoreManager.ImportMode) {
        scope.launch {
            val result = RestoreManager.restore(context, uri, importMode)
            val message = when (result) {
                is rocks.pkb.plektra.backup.RestoreResult.Success ->
                    if (result.fileSummary.missingDictionaries.isEmpty()) context.getString(R.string.restore_completed)
                    else context.getString(R.string.restore_missing_dictionary_packs,
                        result.fileSummary.missingDictionaries.joinToString(", "))
                is rocks.pkb.plektra.backup.RestoreResult.Failure ->
                    context.getString(R.string.restore_failed, result.reason)
            }
            snackbarHostState.showSnackbar(message)

            // Wait a bit for SharedPreferences to be written (apply() is asynchronous)
            kotlinx.coroutines.delay(100)

            // Explicitly reload values after restore to ensure UI is updated
            swipeIncrementalThreshold = SettingsManager.getSwipeIncrementalThreshold(context)
            clipboardRetentionTime = SettingsManager.getClipboardRetentionTime(context)
            sensitiveClipboardRetentionTime = SettingsManager.getSensitiveClipboardRetentionTime(context)
            clipboardFullyMaskSensitive = ClipboardPrivacyPreferences.isFullyMaskSensitive(context)
            clipboardDeleteCodeAfterPaste = ClipboardPrivacyPreferences.isDeleteCodeAfterPaste(context)
        }
    }

    val restoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                when (val inspection = RestoreManager.inspect(context, uri)) {
                    is RestoreInspectionResult.Success -> {
                        val deviceChange = inspection.deviceChange
                        if (deviceChange == null) {
                            performRestore(uri, RestoreManager.ImportMode.UNCHANGED)
                        } else {
                            pendingDeviceChangeRestore = uri to deviceChange
                        }
                    }
                    is RestoreInspectionResult.Failure -> {
                        snackbarHostState.showSnackbar(
                            context.getString(R.string.restore_failed, inspection.reason)
                        )
                    }
                }
            }
        }
    }

    pendingDeviceChangeRestore?.let { (uri, deviceChange) ->
        AlertDialog(
            onDismissRequest = { pendingDeviceChangeRestore = null },
            title = { Text(stringResource(R.string.restore_device_change_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.restore_device_change_message,
                        deviceChange.source.displayName,
                        deviceChange.target.displayName
                    )
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(
                        onClick = {
                            pendingDeviceChangeRestore = null
                            performRestore(uri, RestoreManager.ImportMode.ADAPT_TO_CURRENT_DEVICE)
                        }
                    ) {
                        Text(stringResource(R.string.restore_device_change_adapt))
                    }
                    TextButton(
                        onClick = {
                            pendingDeviceChangeRestore = null
                            performRestore(uri, RestoreManager.ImportMode.UNCHANGED)
                        }
                    ) {
                        Text(stringResource(R.string.restore_device_change_unchanged))
                    }
                    TextButton(onClick = { pendingDeviceChangeRestore = null }) {
                        Text(stringResource(android.R.string.cancel))
                    }
                }
            }
        )
    }

    val destination = currentDestination
        when (destination) {
            AdvancedDestination.Main -> {
                Scaffold(
                    topBar = {
            PlektraSettingsHeader(title = stringResource(R.string.settings_category_advanced), onBack = { navigateBack() })
        },
                    snackbarHost = { SnackbarHost(snackbarHostState) }
                ) { paddingValues ->
                    SettingsSectionScrollColumn(
                        modifier = modifier
                            .fillMaxWidth()
                            .padding(paddingValues)
                    ) {
                        // Trackpad Gesture Settings
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .settingRow(SettingLinkIds.ADVANCED_TRACKPAD_GESTURES) {
                                    navigateTo(AdvancedDestination.TrackpadGestures)
                                }
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.TouchApp,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(24.dp)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = stringResource(R.string.trackpad_gestures_title),
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1
                                        )
                                        Text(
                                            text = stringResource(R.string.trackpad_gestures_description),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1
                                        )
                                    }
                                    FeatureStatusIcon(FeatureStatus.Experimental)
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                // Trackpad provider status row
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 36.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = when {
                                            trackpadProvider == SettingsManager.TRACKPAD_PROVIDER_NATIVE_IME -> Icons.Filled.CheckCircle
                                            shizukuStatus == ShizukuStatus.Connected -> Icons.Filled.CheckCircle
                                            shizukuStatus == ShizukuStatus.NotAuthorized -> Icons.Filled.Warning
                                            else -> Icons.Filled.Error
                                        },
                                        contentDescription = null,
                                        tint = when {
                                            trackpadProvider == SettingsManager.TRACKPAD_PROVIDER_NATIVE_IME -> MaterialTheme.colorScheme.primary
                                            shizukuStatus == ShizukuStatus.Connected -> MaterialTheme.colorScheme.primary
                                            shizukuStatus == ShizukuStatus.NotAuthorized -> MaterialTheme.colorScheme.tertiary
                                            else -> MaterialTheme.colorScheme.error
                                        },
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Text(
                                        text = when {
                                            trackpadProvider == SettingsManager.TRACKPAD_PROVIDER_NATIVE_IME -> stringResource(R.string.trackpad_provider_native_ime_status)
                                            shizukuStatus == ShizukuStatus.Connected -> stringResource(R.string.trackpad_gestures_shizuku_connected)
                                            shizukuStatus == ShizukuStatus.NotAuthorized -> stringResource(R.string.trackpad_gestures_shizuku_not_authorized)
                                            else -> stringResource(R.string.trackpad_gestures_shizuku_not_connected)
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = when {
                                            trackpadProvider == SettingsManager.TRACKPAD_PROVIDER_NATIVE_IME -> MaterialTheme.colorScheme.primary
                                            shizukuStatus == ShizukuStatus.Connected -> MaterialTheme.colorScheme.primary
                                            shizukuStatus == ShizukuStatus.NotAuthorized -> MaterialTheme.colorScheme.tertiary
                                            else -> MaterialTheme.colorScheme.error
                                        }
                                    )
                                }
                            }
                        }

                        // Backup
                        SettingsNavigationRow(
                            title = stringResource(R.string.backup_now),
                            description = stringResource(R.string.backup_now_description),
                            icon = Icons.Filled.Backup,
                            linkId = SettingLinkIds.BACKUP_EXPORT,
                            onClick = {
                                backupLauncher.launch(defaultBackupName())
                            }
                        )

                        // Restore
                        SettingsNavigationRow(
                            title = stringResource(R.string.restore_from_file),
                            description = stringResource(R.string.restore_from_file_description),
                            icon = Icons.Filled.History,
                            linkId = SettingLinkIds.ADVANCED_RESTORE,
                            onClick = {
                                restoreLauncher.launch(arrayOf("application/zip"))
                            }
                        )

                        ShareDestinationSettings()

                        val minThreshold = SettingsManager.getMinSwipeIncrementalThreshold()
                        val maxThreshold = SettingsManager.getMaxSwipeIncrementalThreshold()
                        SettingsSliderRow(
                            title = stringResource(R.string.swipe_incremental_threshold_title),
                            valueLabel = "${String.format("%.1f", swipeIncrementalThreshold)} ${stringResource(R.string.dip_unit)}",
                            icon = Icons.Filled.TouchApp,
                            linkId = SettingLinkIds.ADVANCED_SWIPE_INCREMENTAL_THRESHOLD,
                            // Increasing sensitivity means a shorter swipe distance.
                            value = maxThreshold + minThreshold - swipeIncrementalThreshold,
                            onValueChange = { inverted ->
                                swipeIncrementalThreshold = maxThreshold + minThreshold - inverted
                                SettingsManager.setSwipeIncrementalThreshold(context, swipeIncrementalThreshold)
                            },
                            valueRange = minThreshold..maxThreshold,
                            steps = 16
                        )

                        ClipboardRetentionSetting(
                            title = stringResource(R.string.clipboard_retention_time_title),
                            description = stringResource(R.string.clipboard_retention_time_description),
                            value = clipboardRetentionTime,
                            options = listOf(
                                0L to stringResource(R.string.clipboard_retention_forever),
                                1440L to stringResource(R.string.clipboard_retention_24_hours),
                                10080L to stringResource(R.string.clipboard_retention_days, 7),
                                43200L to stringResource(R.string.clipboard_retention_days, 30),
                                129600L to stringResource(R.string.clipboard_retention_days, 90)
                            ),
                            onSelected = { SettingsManager.setClipboardRetentionTime(context, it) },
                            modifier = Modifier.settingRow(SettingLinkIds.ADVANCED_CLIPBOARD_RETENTION_TIME)
                        )
                        ClipboardRetentionSetting(
                            title = stringResource(R.string.clipboard_sensitive_retention_title),
                            description = stringResource(R.string.clipboard_sensitive_retention_description),
                            value = sensitiveClipboardRetentionTime,
                            options = listOf(5L, 15L, 30L, 60L, 120L).map {
                                it to stringResource(R.string.clipboard_retention_time_minutes, it)
                            },
                            onSelected = { SettingsManager.setSensitiveClipboardRetentionTime(context, it) },
                            info = stringResource(R.string.clipboard_privacy_system_sync_note),
                            modifier = Modifier.settingRow(SettingLinkIds.ADVANCED_SENSITIVE_CLIPBOARD_RETENTION_TIME)
                        )
                        SettingsToggleRow(
                            title = stringResource(R.string.clipboard_fully_mask_sensitive_title),
                            description = stringResource(R.string.clipboard_fully_mask_sensitive_description),
                            checked = clipboardFullyMaskSensitive,
                            icon = Icons.Filled.VisibilityOff,
                            accentRole = SettingsAccentRole.SECONDARY,
                            linkId = SettingLinkIds.ADVANCED_CLIPBOARD_FULLY_MASK_SENSITIVE,
                            onCheckedChange = { enabled ->
                                clipboardFullyMaskSensitive = enabled
                                ClipboardPrivacyPreferences.setFullyMaskSensitive(context, enabled)
                            }
                        )
                        SettingsToggleRow(
                            title = stringResource(R.string.clipboard_delete_code_after_paste_title),
                            description = stringResource(R.string.clipboard_delete_code_after_paste_description),
                            checked = clipboardDeleteCodeAfterPaste,
                            icon = Icons.Filled.DeleteOutline,
                            accentRole = SettingsAccentRole.SECONDARY,
                            linkId = SettingLinkIds.ADVANCED_CLIPBOARD_DELETE_CODE_AFTER_PASTE,
                            onCheckedChange = { enabled ->
                                clipboardDeleteCodeAfterPaste = enabled
                                ClipboardPrivacyPreferences.setDeleteCodeAfterPaste(context, enabled)
                            }
                        )

                        SettingsToggleRow(
                            title = stringResource(R.string.experimental_candidates_view_title),
                            description = stringResource(R.string.experimental_candidates_view_description),
                            checked = experimentalCandidatesViewEnabled,
                            linkId = SettingLinkIds.ADVANCED_EXPERIMENTAL_CANDIDATES_VIEW,
                            onCheckedChange = { enabled ->
                                experimentalCandidatesViewEnabled = enabled
                                SettingsManager.setExperimentalCandidatesViewEnabled(context, enabled)
                            }
                        )

                        if (rocks.pkb.plektra.inputmethod.DisplayCorners.hasRoundedDisplay(context) ||
                            SettingsManager.getTitan2EliteRoundedCornerInsetsEnabled(context)) {
                            Surface(modifier = Modifier.fillMaxWidth()
                                .settingRow("advanced.corner_calibration") {
                                    context.startActivity(Intent(context, CornerCalibrationActivity::class.java))
                                }) {
                                Column(Modifier.padding(16.dp)) {
                                    Text(stringResource(R.string.corner_calibration_title),
                                        style = MaterialTheme.typography.titleMedium)
                                    Text(stringResource(R.string.corner_calibration_description),
                                        style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }

                        Surface(modifier = Modifier.fillMaxWidth().settingRow("advanced.key_correction") {
                            context.startActivity(Intent(context, rocks.pkb.plektra.training.KeyCorrectionActivity::class.java))
                        }) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.TouchApp,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(24.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.key_correction_calibration_title),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = stringResource(R.string.key_correction_calibration_summary),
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

                        Surface(modifier = Modifier.fillMaxWidth().settingRow("advanced.typing_training") {
                            context.startActivity(Intent(context, rocks.pkb.plektra.training.TypingTrainingActivity::class.java))
                        }) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Keyboard,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(24.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.typing_training_title),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = stringResource(R.string.typing_training_settings_description),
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

                        if (offersNotifications(context)) NotificationPermissionRow()
                        TypingTrainingReminderSetting()
                        UpdateReminderSetting()

                        Surface(modifier = Modifier.fillMaxWidth().settingRow("advanced.notes") {
                            context.startActivity(Intent(context, NotesActivity::class.java))
                        }) {
                            Column(Modifier.padding(16.dp)) {
                                Text(stringResource(R.string.notes_title), style = MaterialTheme.typography.titleMedium)
                                Text(stringResource(R.string.notes_description), style = MaterialTheme.typography.bodySmall)
                            }
                        }

                        DebugShowcaseExportSetting()

                        // Show Tutorial
                        SettingsNavigationRow(
                            title = stringResource(R.string.tutorial_show),
                            description = stringResource(R.string.tutorial_review_description),
                            icon = Icons.Filled.Info,
                            linkId = SettingLinkIds.ADVANCED_SHOW_TUTORIAL,
                            onClick = {
                                SettingsManager.resetTutorialCompleted(context)
                                val intent = Intent(context, TutorialActivity::class.java)
                                context.startActivity(intent)
                            }
                        )

                        SettingsNavigationRow(
                            title = stringResource(R.string.tutorial_show_release_notes),
                            description = stringResource(R.string.tutorial_show_release_notes_description),
                            icon = Icons.Filled.History,
                            linkId = SettingLinkIds.ADVANCED_SHOW_RELEASE_NOTES_TUTORIAL,
                            onClick = {
                                val intent = Intent(context, TutorialActivity::class.java).apply {
                                    putExtra(TutorialActivity.EXTRA_UPDATE_TUTORIAL, true)
                                    putExtra(TutorialActivity.EXTRA_PREVIEW_UPDATE_TUTORIAL, true)
                                    putExtra(TutorialActivity.EXTRA_PREVIOUS_VERSION, "0.84beta")
                                }
                                context.startActivity(intent)
                            }
                        )
                    }
                }
            }

            AdvancedDestination.TrackpadGestures -> {
                TrackpadGestureSettingsScreen(
                    modifier = modifier,
                    onBack = { navigateBack() }
                )
            }

        }

}

/** Pages of the Advanced screen; [name] is the `settings.child.advanced` extra value. */
private sealed class AdvancedDestination(val name: String) {
    object Main : AdvancedDestination(ADVANCED_DESTINATION_MAIN)
    object TrackpadGestures : AdvancedDestination(ADVANCED_DESTINATION_TRACKPAD_GESTURES)

    companion object {
        fun fromName(name: String): AdvancedDestination = when (name) {
            ADVANCED_DESTINATION_TRACKPAD_GESTURES -> TrackpadGestures
            else -> Main
        }
    }
}

@Composable
private fun ClipboardRetentionSetting(
    title: String,
    description: String,
    value: Long,
    options: List<Pair<Long, String>>,
    onSelected: (Long) -> Unit,
    modifier: Modifier = Modifier,
    info: String? = null
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = options.firstOrNull { it.first == value }?.second
        ?: stringResource(R.string.clipboard_retention_time_minutes, value)
    Surface(modifier = modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f)
                )
                if (!info.isNullOrEmpty()) {
                    SettingsInfoButton(title = title, text = info)
                }
            }
            Text(description, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            androidx.compose.foundation.layout.Box {
                OutlinedButton(onClick = { expanded = true }) { Text(selectedLabel) }
                androidx.compose.material3.DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    options.forEach { (minutes, label) ->
                        androidx.compose.material3.DropdownMenuItem(text = { Text(label) }, onClick = {
                            onSelected(minutes)
                            expanded = false
                        })
                    }
                }
            }
        }
    }
}
