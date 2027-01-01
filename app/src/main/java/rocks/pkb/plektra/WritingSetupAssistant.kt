package rocks.pkb.plektra

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import rocks.pkb.plektra.dictionaries.DictionaryRepositoryManager
import rocks.pkb.plektra.dictionaries.WritingSetupError
import rocks.pkb.plektra.dictionaries.WritingSetupState
import rocks.pkb.plektra.dictionaries.WritingSetupViewModel
import java.util.Locale

private tailrec fun Context.findComponentActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.findComponentActivity()
    else -> null
}

private fun formatLanguageName(code: String, uiLocale: Locale): String =
    Locale.forLanguageTag(code)
        .getDisplayLanguage(uiLocale)
        .replaceFirstChar { it.titlecase(uiLocale) }

private fun formatLanguageList(codes: List<String>, uiLocale: Locale): String =
    codes.joinToString(", ") { formatLanguageName(it, uiLocale) }

private fun formatPackTitle(codes: List<String>, uiLocale: Locale): String =
    codes.joinToString(" + ") { formatLanguageName(it, uiLocale) }

/**
 * Integrated writing-language and language-model setup assistant for the first tutorial page.
 * Hosted on the owning [ComponentActivity] so downloads continue while swiping through the tutorial
 * or recreating the activity after an app-language change.
 */
@Composable
internal fun WritingSetupAssistant(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val activity = remember(context) {
        requireNotNull(context.findComponentActivity()) {
            "WritingSetupAssistant requires a ComponentActivity host"
        }
    }
    val viewModel = remember(activity) {
        ViewModelProvider(activity)[WritingSetupViewModel::class.java]
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.onResume()
    }
    val state by viewModel.state.collectAsStateWithLifecycle()

    WritingSetupAssistantContent(
        state = state,
        onToggleLanguage = viewModel::toggle,
        onInstall = viewModel::install,
        onUseDictionaries = viewModel::useDictionaries,
        onCancel = viewModel::cancel,
        onOpenAdvancedManagement = {
            openSettingEntryByLink(context, SettingLinkIds.LANGUAGE_MODELS)
        },
        modifier = modifier
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WritingSetupAssistantContent(
    state: WritingSetupState,
    onToggleLanguage: (String) -> Unit,
    onInstall: () -> Unit,
    onUseDictionaries: () -> Unit,
    onCancel: () -> Unit,
    onOpenAdvancedManagement: () -> Unit,
    modifier: Modifier = Modifier
) {
    val config = LocalConfiguration.current
    val uiLocale = config.locales[0] ?: Locale.getDefault()
    val compact = config.screenHeightDp <= 640 || config.screenWidthDp <= 360
    val canChange = !state.loading && state.transfer == null
    var showLanguageDialog by remember { mutableStateOf(false) }

    val sortedChoices = remember(state.choices, uiLocale) {
        state.choices
            .distinct()
            .map { code -> code to formatLanguageName(code, uiLocale) }
            .sortedBy { it.second.lowercase(uiLocale) }
    }
    val quickUnselectedEnglish = "en".takeIf {
        it in state.choices && it !in state.selected
    }
    val hasMoreChoices = state.choices.any { code ->
        code !in state.selected && code != quickUnselectedEnglish
    }

    val hasModel = state.modelLanguages.isNotEmpty()
    val uncoveredLanguages = state.selected.filter { it !in state.modelLanguages }
    val localDicts = state.localDictionaryLanguages.filter { it in state.selected }
    val missingLocalDicts = state.selected.filter { it !in localDicts }
    val allSelectedHaveLocalDicts = state.selected.isNotEmpty() && missingLocalDicts.isEmpty()
    val modelNeedsDictionaries = state.modelLanguages.any { it !in state.localDictionaryLanguages }
    val cardShape = RoundedCornerShape(SettingsSpace.cardCorner)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, cardShape)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, cardShape)
            .padding(if (compact) 12.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 10.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(if (compact) 30.dp else 34.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.Language,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(18.dp)
                )
            }
            Text(
                text = stringResource(R.string.writing_setup_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .weight(1f)
                    .semantics { heading() }
            )
        }

        // Writing language chips (single multi-select entry point)
        if (state.choices.isNotEmpty()) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                state.selected.forEach { code ->
                    val label = formatLanguageName(code, uiLocale)
                    val canUnselect = canChange && state.selected.size > 1
                    FilterChip(
                        selected = true,
                        onClick = { onToggleLanguage(code) },
                        enabled = canUnselect,
                        label = { Text(label) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    )
                }
                if (quickUnselectedEnglish != null) {
                    FilterChip(
                        selected = false,
                        onClick = { onToggleLanguage(quickUnselectedEnglish) },
                        enabled = canChange,
                        label = { Text(formatLanguageName(quickUnselectedEnglish, uiLocale)) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.Add,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    )
                }
                if (hasMoreChoices) {
                    AssistChip(
                        onClick = { showLanguageDialog = true },
                        enabled = canChange,
                        label = { Text(stringResource(R.string.writing_setup_more_languages)) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.Add,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    )
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        // Recommendation / Transfer / Fallback section
        val transfer = state.transfer
        when {
            transfer != null -> {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = if (hasModel) {
                            formatPackTitle(state.modelLanguages, uiLocale)
                        } else {
                            stringResource(R.string.writing_setup_downloading_generic)
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (transfer.total > 0L) {
                        LinearProgressIndicator(
                            progress = {
                                (transfer.done.toFloat() / transfer.total.toFloat()).coerceIn(0f, 1f)
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = if (transfer.done >= transfer.total) {
                                stringResource(R.string.writing_setup_verifying)
                            } else {
                                stringResource(
                                    R.string.writing_setup_download_progress,
                                    DictionaryRepositoryManager.formatFileSize(transfer.done),
                                    DictionaryRepositoryManager.formatFileSize(transfer.total)
                                )
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            text = stringResource(R.string.writing_setup_downloading_generic),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Text(
                        text = stringResource(R.string.writing_setup_continue_while_downloading),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                    ) {
                        Text(stringResource(R.string.writing_setup_cancel))
                    }
                }
            }

            state.loading && !hasModel -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp
                    )
                    Text(
                        text = stringResource(R.string.writing_setup_loading),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            hasModel -> {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if ((state.active && state.downloadBytes == 0L) || state.dictionariesOnly) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (state.active && state.downloadBytes == 0L) {
                                Icon(
                                    imageVector = Icons.Filled.CheckCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            Text(
                                text = stringResource(
                                    if (state.active && state.downloadBytes == 0L) R.string.writing_setup_status_active
                                    else R.string.writing_setup_status_dictionaries
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }

                    Text(
                        text = formatPackTitle(state.modelLanguages, uiLocale),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Text(
                        text = stringResource(R.string.writing_setup_pack_benefit),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (state.downloadBytes > 0L && modelNeedsDictionaries) {
                        Text(
                            text = stringResource(R.string.writing_setup_includes_dicts),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else if (state.downloadBytes == 0L && !state.active) {
                        Text(
                            text = stringResource(R.string.writing_setup_ready_local),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (uncoveredLanguages.isNotEmpty()) {
                        val uncoveredLabels = formatLanguageList(uncoveredLanguages, uiLocale)
                        val allUncoveredHaveLocalDicts = uncoveredLanguages.all { it in localDicts }
                        Text(
                            text = stringResource(
                                if (allUncoveredHaveLocalDicts) R.string.writing_setup_partial_coverage_local
                                else R.string.writing_setup_partial_coverage_missing,
                                uncoveredLabels
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    state.error?.let { error ->
                        WritingSetupErrorBanner(error = error)
                    }

                    if (!(state.active && state.downloadBytes == 0L)) {
                        val sizeLabel = DictionaryRepositoryManager.formatFileSize(state.downloadBytes)
                        val primaryLabel = when {
                            state.error != null -> stringResource(R.string.writing_setup_retry)
                            state.downloadBytes == 0L -> stringResource(R.string.writing_setup_activate_local)
                            state.active -> stringResource(R.string.writing_setup_update_pack, sizeLabel)
                            else -> stringResource(R.string.writing_setup_download_and_enable, sizeLabel)
                        }
                        Button(
                            onClick = onInstall,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                        ) {
                            if (state.downloadBytes > 0L && state.error == null) {
                                Icon(
                                    imageVector = Icons.Filled.Download,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                            }
                            Text(
                                text = primaryLabel,
                                textAlign = TextAlign.Center
                            )
                        }

                        if (!state.dictionariesOnly && !state.active) {
                            OutlinedButton(
                                onClick = onUseDictionaries,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                            ) {
                                Text(
                                    text = stringResource(
                                        if (allSelectedHaveLocalDicts) R.string.writing_setup_use_dictionaries
                                        else R.string.writing_setup_continue_without_model
                                    ),
                                    textAlign = TextAlign.Center
                                )
                            }
                        }

                        if (state.dictionariesOnly || !allSelectedHaveLocalDicts) {
                            LocalDictionaryStatusNote(
                                localDicts = localDicts,
                                missingLocalDicts = missingLocalDicts,
                                dictionariesOnly = state.dictionariesOnly,
                                uiLocale = uiLocale
                            )
                        }
                    }
                }
            }

            else -> {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = stringResource(
                            if (allSelectedHaveLocalDicts) R.string.writing_setup_unavailable_with_local
                            else R.string.writing_setup_unavailable_no_local
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    LocalDictionaryStatusNote(
                        localDicts = localDicts,
                        missingLocalDicts = missingLocalDicts,
                        dictionariesOnly = state.dictionariesOnly,
                        uiLocale = uiLocale
                    )

                    state.error?.let { error ->
                        WritingSetupErrorBanner(error = error)
                    }

                    if (!state.dictionariesOnly) {
                        OutlinedButton(
                            onClick = onUseDictionaries,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                        ) {
                            Text(
                                text = stringResource(
                                    if (allSelectedHaveLocalDicts) R.string.writing_setup_use_dictionaries
                                    else R.string.writing_setup_continue_without_model
                                ),
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }
        }

        // Secondary advanced management link (never mandatory)
        TextButton(
            onClick = onOpenAdvancedManagement,
            enabled = canChange,
            modifier = Modifier.heightIn(min = 44.dp),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Tune,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.writing_setup_manage_all),
                style = MaterialTheme.typography.labelLarge
            )
        }
    }

    if (showLanguageDialog && canChange) {
        AlertDialog(
            onDismissRequest = { showLanguageDialog = false },
            title = {
                Text(stringResource(R.string.writing_setup_dialog_title))
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    sortedChoices.forEach { (code, label) ->
                        val checked = code in state.selected
                        val enabled = !checked || state.selected.size > 1
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = checked,
                                    enabled = enabled,
                                    role = Role.Checkbox,
                                    onValueChange = { onToggleLanguage(code) }
                                )
                                .padding(horizontal = 4.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = null,
                                enabled = enabled
                            )
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (enabled) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLanguageDialog = false }) {
                    Text(stringResource(R.string.writing_setup_done))
                }
            }
        )
    }
}

@Composable
private fun LocalDictionaryStatusNote(
    localDicts: List<String>,
    missingLocalDicts: List<String>,
    dictionariesOnly: Boolean,
    uiLocale: Locale
) {
    val text = when {
        missingLocalDicts.isEmpty() && localDicts.isNotEmpty() -> {
            if (!dictionariesOnly) return
            stringResource(R.string.writing_setup_dictionaries_selected_all)
        }
        localDicts.isNotEmpty() -> stringResource(
            R.string.writing_setup_local_dicts_partial,
            formatLanguageList(localDicts, uiLocale),
            formatLanguageList(missingLocalDicts, uiLocale)
        )
        else -> stringResource(R.string.writing_setup_local_dicts_none)
    }
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun WritingSetupErrorBanner(
    error: WritingSetupError
) {
    val messageRes = when (error) {
        WritingSetupError.NETWORK -> R.string.writing_setup_error_network
        WritingSetupError.INTEGRITY -> R.string.writing_setup_error_integrity
        WritingSetupError.STORAGE -> R.string.writing_setup_error_storage
    }
    val bannerShape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(bannerShape)
            .background(MaterialTheme.colorScheme.errorContainer, bannerShape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = Icons.Filled.Error,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp)
        )
        Text(
            text = stringResource(messageRes),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.weight(1f)
        )
    }
}
