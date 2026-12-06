package rocks.pkb.plektra

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import rocks.pkb.plektra.update.UpdateReminderInterval
import rocks.pkb.plektra.update.shouldUseGithubUpdateChecks

@Composable
internal fun updateReminderLabel(interval: UpdateReminderInterval): String = stringResource(
    when (interval) {
        UpdateReminderInterval.ONCE -> R.string.update_reminder_once
        UpdateReminderInterval.DAILY -> R.string.update_reminder_daily
        UpdateReminderInterval.EVERY_THREE_DAYS -> R.string.update_reminder_every_3_days
        UpdateReminderInterval.WEEKLY -> R.string.update_reminder_weekly
        UpdateReminderInterval.OFF -> R.string.update_reminder_off
    }
)

/** How often an available update is announced; only where Plektra checks GitHub itself. */
@Composable
internal fun UpdateReminderSetting() {
    val context = LocalContext.current
    if (!shouldUseGithubUpdateChecks(context)) return
    var interval by remember { mutableStateOf(SettingsManager.getUpdateReminderInterval(context)) }
    var choosing by remember { mutableStateOf(false) }
    Surface(modifier = Modifier.fillMaxWidth().settingRow("advanced.update_reminders") { choosing = true }) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.NotificationsActive,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(24.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.update_reminder_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    updateReminderLabel(interval),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
    if (choosing) {
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text(stringResource(R.string.update_reminder_title)) },
            text = {
                Column {
                    Text(
                        stringResource(R.string.update_reminder_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    UpdateReminderInterval.entries.forEach { option ->
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable {
                                interval = option
                                SettingsManager.setUpdateReminderInterval(context, option)
                                choosing = false
                            },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = option == interval, onClick = null)
                            Text(updateReminderLabel(option), modifier = Modifier.padding(start = 8.dp, top = 12.dp, bottom = 12.dp))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.cancel)) } }
        )
    }
}
