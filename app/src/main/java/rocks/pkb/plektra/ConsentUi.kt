package rocks.pkb.plektra

import android.widget.Toast
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable
internal fun PermissionExplanation(
    title: Int, body: Int, confirm: Int, dismiss: Int,
    onDismiss: () -> Unit, onConfirm: () -> Unit, onDecline: () -> Unit = onDismiss
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = { Text(stringResource(body), Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(confirm)) } },
        dismissButton = { TextButton(onClick = onDecline) { Text(stringResource(dismiss)) } }
    )
}

/** Android manages the service switch. Each Plektra feature manages only its own purpose. */
@Composable
internal fun ConsentDialog(
    purpose: ConsentPurpose,
    granted: Boolean,
    onDismiss: () -> Unit,
    onChanged: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val needsAndroid = purpose.keyFilter && !isClicksLauncherInterceptionEnabled(context)
    val sharing = purpose == ConsentPurpose.TRAINING
    fun decide(allow: Boolean) {
        if (!purpose.setGranted(context, allow)) {
            Toast.makeText(context, R.string.clicks_consent_error, Toast.LENGTH_LONG).show()
            return
        }
        onChanged(allow)
        if (allow && needsAndroid && !isClicksLauncherInterceptionEnabled(context) &&
            !AccessibilitySettingsLauncher.open(context)
        ) Toast.makeText(context, R.string.clicks_settings_unavailable, Toast.LENGTH_LONG).show()
    }
    PermissionExplanation(
        title = when {
            purpose == ConsentPurpose.CLICKS && !granted -> R.string.clicks_disclosure_title
            sharing && granted -> R.string.consent_training
            else -> purpose.title
        },
        body = purpose.disclosure,
        confirm = when {
            granted && needsAndroid -> R.string.clicks_manage
            granted -> R.string.close
            needsAndroid -> R.string.clicks_consent
            sharing -> R.string.typing_training_share_consent_confirm
            else -> R.string.consent_allow
        },
        dismiss = if (granted) R.string.clicks_revoke else R.string.clicks_decline,
        onDismiss = onDismiss,
        onConfirm = { if (granted && !needsAndroid) onDismiss() else decide(true) },
        onDecline = { if (granted) decide(false) else onDismiss() }
    )
}

@Composable
internal fun RefreshPermissionsOnResume(refresh: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    val latest by rememberUpdatedState(refresh)
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) latest() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
}

@Composable
internal fun ConsentRow(purpose: ConsentPurpose, linkId: String, enabled: Boolean = true) {
    val context = LocalContext.current
    var granted by remember(purpose) { mutableStateOf(purpose.granted(context)) }
    var android by remember { mutableStateOf(!purpose.keyFilter || isClicksLauncherInterceptionEnabled(context)) }
    var show by rememberSaveable(purpose) { mutableStateOf(false) }
    RefreshPermissionsOnResume {
        granted = purpose.granted(context)
        android = !purpose.keyFilter || isClicksLauncherInterceptionEnabled(context)
    }
    SettingsNavigationRow(
        icon = Icons.Filled.VerifiedUser,
        title = stringResource(purpose.title),
        linkId = linkId,
        value = stringResource(when {
            !granted -> R.string.mac_command_status_off
            !android -> R.string.mac_command_status_android_off
            !enabled -> R.string.mac_command_status_paused
            else -> R.string.consent_allowed
        }),
        description = stringResource(when {
            granted && !android -> R.string.mac_command_android_off
            granted -> R.string.consent_manage
            purpose == ConsentPurpose.LAUNCHER -> R.string.consent_launcher_summary
            purpose == ConsentPurpose.EDITING -> R.string.mac_command_summary
            else -> R.string.consent_speech_summary
        }),
        onClick = { show = true }
    )
    if (show) ConsentDialog(purpose, granted, onDismiss = { show = false }) {
        granted = it
        show = false
    }
}
