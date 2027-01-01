package rocks.pkb.plektra.dictionaries

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingLinkIds
import rocks.pkb.plektra.openSettingEntryByLink
import java.util.Locale

@Composable
internal fun LanguagePackList(
    models: List<LanguagePack>,
    state: LanguagePackState,
    locale: Locale,
    dictionariesBusy: Boolean,
    onEnabled: (Boolean) -> Unit,
    onInstall: (LanguagePack) -> Unit,
    onCancel: () -> Unit,
    onRemove: (LanguagePack) -> Unit,
    onRetry: () -> Unit
) {
    val context = LocalContext.current
    val canChange = state.transfer == null && !state.removing && !dictionariesBusy
    LazyColumn(
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "overview") {
            Column {
                Text(stringResource(R.string.packs_overview), style = MaterialTheme.typography.bodyMedium)
                if (state.missingSetting != null) {
                    TextButton(onClick = { openSettingEntryByLink(context, state.missingSetting) }) {
                        Text(stringResource(if (state.missingSetting == SettingLinkIds.AUTO_CORRECTION_EXPERIMENTAL_SUGGESTIONS)
                            R.string.pack_need_engine else R.string.pack_need_bar))
                    }
                }
                if (state.installed.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().toggleable(state.enabled, enabled = canChange, role = Role.Switch,
                            onValueChange = onEnabled).padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.packs_enable), Modifier.weight(1f))
                        Switch(state.enabled, onCheckedChange = null, enabled = canChange)
                    }
                }
                TextButton(onClick = { openSettingEntryByLink(context, SettingLinkIds.MAIN_CUSTOM_INPUT_STYLES) }) {
                    Text(stringResource(R.string.packs_input_styles))
                }
            }
        }
        if (state.offline) {
            item(key = "offline") {
                Text(stringResource(R.string.packs_offline), style = MaterialTheme.typography.bodyMedium)
                TextButton(enabled = canChange && !state.loading, onClick = onRetry) {
                    Text(stringResource(R.string.installed_dictionaries_refresh))
                }
            }
        }
        if (models.isEmpty() && !state.loading) {
            item { Text(stringResource(R.string.installed_models_empty)) }
        }
        items(models, key = { "pack-${it.id}" }) { model ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.large
            ) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val title = model.displayName(locale)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        if (model.installed != null) {
                            IconButton(enabled = canChange, onClick = { onRemove(model) }) {
                                Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.pack_remove, title))
                            }
                        }
                    }
                    val status = when {
                        model.hasUpdate -> R.string.pack_update_available
                        model.installed?.isLegacyFlat == true -> R.string.installed_models_bundled_badge
                        model.installed != null -> R.string.installed_dictionaries_installed_badge
                        else -> null
                    }
                    if (status != null) {
                        Text(stringResource(status), color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge)
                    }
                    val size = if (model.downloadBytes > 0) model.downloadBytes else model.installed?.sizeBytes ?: 0L
                    val license = model.available?.license ?: model.installed?.license.orEmpty()
                    val formattedSize = DictionaryRepositoryManager.formatFileSize(size)
                    val detailsText = if (license.isNotBlank()) {
                        stringResource(R.string.pack_details, formattedSize, license)
                    } else {
                        formattedSize
                    }
                    Text(
                        detailsText,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (model.dictionary != null) {
                        Text(stringResource(if (model.modelDownload != null) R.string.pack_includes_dictionary
                            else R.string.pack_missing_dictionary), style = MaterialTheme.typography.bodySmall)
                    }
                    val transfer = state.transfer?.takeIf { it.id == model.id }
                    if (transfer != null) {
                        LinearProgressIndicator(
                            progress = { transfer.done.toFloat() / transfer.total },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            if (transfer.done == transfer.total) stringResource(R.string.pack_verifying)
                            else stringResource(R.string.installed_dictionaries_download_progress,
                                DictionaryRepositoryManager.formatFileSize(transfer.done),
                                DictionaryRepositoryManager.formatFileSize(transfer.total)),
                            style = MaterialTheme.typography.labelLarge
                        )
                        TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
                    } else if (model.downloadBytes > 0L) {
                        Button(enabled = canChange, onClick = { onInstall(model) }) {
                            Text(stringResource(when {
                                model.hasUpdate -> R.string.pack_update
                                model.installed != null -> R.string.pack_add_dictionary
                                !model.matchesStyle || state.missingSetting != null -> R.string.pack_download_only
                                else -> R.string.pack_install
                            }))
                        }
                    }
                }
            }
        }
    }
}
