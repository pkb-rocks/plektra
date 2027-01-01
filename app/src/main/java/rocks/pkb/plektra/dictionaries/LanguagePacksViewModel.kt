package rocks.pkb.plektra.dictionaries

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rocks.pkb.plektra.KeyboardBarConfiguration
import rocks.pkb.plektra.PlektraApplication
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingLinkIds
import rocks.pkb.plektra.SettingsManager
import java.util.Locale

internal data class LanguagePack(
    val id: String,
    val installed: InstalledModel?,
    val available: ModelItem?,
    val dictionary: DictionaryItem?,
    val matchesStyle: Boolean = false
) {
    val languages = installed?.languages ?: available?.languages.orEmpty()
    val hasUpdate = installed != null && available != null &&
        !installed.sha256.equals(available.sha256, ignoreCase = true) &&
        (ModelRepositoryManager.releaseNumber(available.url) ?: 0) > (installed.releaseNumber ?: 0)
    val modelDownload = available?.takeIf { installed == null || hasUpdate }
    val downloadBytes = (modelDownload?.bytes ?: 0L) + (dictionary?.bytes ?: 0L)

    fun displayName(locale: Locale) = languages.joinToString(" + ") {
        Locale.forLanguageTag(it).getDisplayLanguage(locale).replaceFirstChar { c -> c.titlecase(locale) }
    }
}

internal fun languagePacks(
    installed: List<InstalledModel>,
    catalog: List<ModelItem>,
    dictionaries: List<DictionaryItem>,
    installedFiles: Set<String>,
    preferred: List<String>
): List<LanguagePack> {
    val local = installed.associateBy { it.id }
    val remote = catalog.associateBy { it.id }
    val missing = dictionaries.filter { it.filename !in installedFiles }.associateBy { it.filename }
    return (local.keys + remote.keys).map { id ->
        val languages = local[id]?.languages ?: remote[id]?.languages.orEmpty()
        val language = languages.firstOrNull()
        LanguagePack(id, local[id], remote[id], missing["${language}_base.dict"],
            matchesStyle = languages.isNotEmpty() && languages.all { it in preferred })
    }.sortedWith(
        compareByDescending<LanguagePack> { it.hasUpdate }
            .thenByDescending { it.matchesStyle }
            .thenByDescending { pack -> pack.languages.count { it in preferred } }
            .thenBy { preferred.indexOf(it.languages.firstOrNull()).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE }
            .thenByDescending { it.installed != null }
            .thenBy { it.id }
    )
}

// A stale Pages cache must not roll back a release pinned by the APK or a prior refresh.
// Newer manifests may intentionally withdraw an item, so use their complete membership.
internal fun freshModelCatalog(current: List<ModelItem>, remote: List<ModelItem>?): List<ModelItem>? {
    if (remote.isNullOrEmpty()) return null
    val pinned = current.mapNotNull { ModelRepositoryManager.releaseNumber(it.url) }.maxOrNull()
    if (pinned != null && remote.none { (ModelRepositoryManager.releaseNumber(it.url) ?: 0) >= pinned }) return null
    val known = current.associateBy { it.id }
    for (item in remote) {
        val version = ModelRepositoryManager.releaseNumber(item.url) ?: return null
        if (version < 3) return null // v3 is the first published model release.
        val existing = known[item.id] ?: continue
        val minimum = ModelRepositoryManager.releaseNumber(existing.url) ?: continue
        if (version < minimum || (version == minimum && !item.sha256.equals(existing.sha256, true))) return null
    }
    return remote
}

internal fun missingSuggestionSetting(engine: Boolean, bar: Boolean): String? = when {
    !engine -> SettingLinkIds.AUTO_CORRECTION_EXPERIMENTAL_SUGGESTIONS
    !bar -> SettingLinkIds.AUTO_CORRECTION_SUGGESTIONS
    else -> null
}

internal data class PackTransfer(val id: String, val done: Long, val total: Long)
// Equal failures from two requests must advance the snackbar effect independently.
internal class DictionaryNotice(val name: String, val result: DownloadResult)
internal data class LanguagePackState(
    val installed: List<InstalledModel> = emptyList(),
    val catalog: List<ModelItem> = emptyList(),
    val loading: Boolean = false,
    val offline: Boolean = false,
    val enabled: Boolean,
    val missingSetting: String? = null,
    val removing: Boolean = false,
    val transfer: PackTransfer? = null,
    val dictionaryProgress: Map<String, Pair<Long, Long>> = emptyMap(),
    val dictionaryNotices: List<DictionaryNotice> = emptyList(),
    val dictionaryRevision: Int = 0,
    val packRevision: Int = 0,
    val setupError: WritingSetupError? = null,
    val message: Int? = null
)

internal class LanguagePacksViewModel(application: Application) : AndroidViewModel(application) {
    private val packs = (application as PlektraApplication).languagePacks
    val state = packs.state
    private var opened = false

    fun open() {
        if (opened) return
        opened = true
        refresh()
    }

    fun onResume() = packs.onResume(opened)
    fun refresh() = packs.refresh()
    fun setEnabled(enabled: Boolean) = packs.setEnabled(enabled)
    fun dismissMessage() = packs.dismissMessage()
    fun cancel() = packs.cancel()
    fun dismissDictionaryNotice() = packs.dismissDictionaryNotice()
    fun downloadDictionary(
        item: DictionaryItem,
        fetch: suspend (android.content.Context, DictionaryItem, ((Long, Long) -> Unit)?) -> DownloadResult =
            DictionaryRepositoryManager::downloadDictionary
    ) = packs.downloadDictionary(item, fetch)
    fun install(pack: LanguagePack) = packs.install(pack)
    fun remove(pack: LanguagePack) = packs.remove(pack)
}

/** Both entry points observe the same transfers, even after the tutorial Activity has finished. */
internal class LanguagePackStore(
    private val context: Application,
    private val fetchDictionary: suspend (android.content.Context, DictionaryItem, ((Long, Long) -> Unit)?) -> DownloadResult =
        DictionaryRepositoryManager::downloadDictionary,
    private val fetchModel: suspend (android.content.Context, ModelItem, ((Long, Long) -> Unit)?) -> ModelDownloadResult =
        ModelRepositoryManager::downloadModel
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutable = MutableStateFlow(
        LanguagePackState(enabled = SettingsManager.getNeuralLmRerankEnabled(context))
    )
    val state = mutable.asStateFlow()
    private var download: Job? = null

    fun onResume(opened: Boolean) {
        val missing = missingSuggestionSetting(
            SettingsManager.isExperimentalSuggestionsEnabled(context),
            KeyboardBarConfiguration.activePresentation(context).suggestions
        )
        mutable.update { it.copy(enabled = SettingsManager.getNeuralLmRerankEnabled(context), missingSetting = missing) }
        if (opened && mutable.value.transfer == null) reloadInstalled()
    }

    fun refresh() {
        if (mutable.value.loading || mutable.value.removing) return
        mutable.update { it.copy(loading = true) }
        scope.launch {
            val installed = withContext(Dispatchers.IO) { ModelRepositoryManager.listInstalledModels(context) }
            val fallback = withContext(Dispatchers.IO) { ModelRepositoryManager.offlineCatalog(context).items }
            mutable.update { it.copy(installed = installed, catalog = it.catalog.ifEmpty { fallback }) }
            val remote = ModelRepositoryManager.fetchManifest().getOrNull()?.items
            mutable.update { previous ->
                val fresh = freshModelCatalog(previous.catalog, remote)
                previous.copy(
                    catalog = fresh ?: previous.catalog,
                    loading = false,
                    offline = fresh == null
                )
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        SettingsManager.setNeuralLmRerankEnabled(context, enabled)
        mutable.update { it.copy(enabled = enabled) }
    }

    fun dismissMessage() = mutable.update { it.copy(message = null) }

    fun cancel() = download?.cancel()

    fun dismissDictionaryNotice() = mutable.update { it.copy(dictionaryNotices = it.dictionaryNotices.drop(1)) }

    fun downloadDictionary(
        item: DictionaryItem,
        fetch: suspend (android.content.Context, DictionaryItem, ((Long, Long) -> Unit)?) -> DownloadResult =
            DictionaryRepositoryManager::downloadDictionary
    ) {
        if (mutable.value.transfer != null || item.id in mutable.value.dictionaryProgress) return
        fun progress(done: Long, total: Long) {
            mutable.update { it.copy(dictionaryProgress = it.dictionaryProgress + (item.id to (done to total))) }
        }
        progress(0, item.bytes)
        scope.launch {
            try {
                val result = fetch(context, item) { done, total ->
                    val last = mutable.value.dictionaryProgress[item.id]?.first ?: 0L
                    if (done == total || done - last >= 128 * 1024) progress(done, total)
                }
                mutable.update {
                    it.copy(
                        dictionaryNotices = it.dictionaryNotices + DictionaryNotice(item.name, result),
                        dictionaryRevision = if (result is DownloadResult.Success) it.dictionaryRevision + 1
                            else it.dictionaryRevision
                    )
                }
            } finally {
                mutable.update { it.copy(dictionaryProgress = it.dictionaryProgress - item.id) }
            }
        }
    }

    fun activateSetup(neural: Boolean) {
        // Dictionary corrections use the engine even when both suggestion rows are hidden.
        SettingsManager.setExperimentalSuggestionsEnabled(context, true)
        setEnabled(neural)
        mutable.update { it.copy(missingSetting = null, setupError = null) }
    }

    fun dismissSetupError() = mutable.update { it.copy(setupError = null) }

    fun install(pack: LanguagePack, setup: Boolean = false) {
        val state = mutable.value
        if (state.transfer != null || state.removing || state.dictionaryProgress.isNotEmpty()) return
        if (pack.downloadBytes == 0L) {
            if (setup && pack.installed != null) activateSetup(true)
            return
        }
        val activate = pack.matchesStyle && pack.installed == null && !state.enabled && state.missingSetting == null
        mutable.update { it.copy(transfer = PackTransfer(pack.id, 0, pack.downloadBytes), message = null, setupError = null) }
        download = scope.launch {
            var offset = 0L
            fun progress(bytes: Long, total: Long) {
                val done = offset + bytes
                val last = mutable.value.transfer?.done ?: 0
                if (bytes == total || done - last >= 128 * 1024) {
                    mutable.update { it.copy(transfer = PackTransfer(pack.id, done, pack.downloadBytes)) }
                }
            }
            try {
                pack.dictionary?.let {
                    val error = when (fetchDictionary(context, it, ::progress)) {
                        is DownloadResult.Success -> null
                        DownloadResult.NetworkError -> WritingSetupError.NETWORK
                        DownloadResult.InvalidFormat, DownloadResult.HashMismatch -> WritingSetupError.INTEGRITY
                        DownloadResult.CopyError -> WritingSetupError.STORAGE
                    }
                    if (error != null) {
                        mutable.update { state ->
                            if (setup) state.copy(setupError = error)
                            else state.copy(message = R.string.pack_dictionary_failed)
                        }
                        return@launch
                    }
                    offset = it.bytes
                }
                val result = pack.modelDownload?.let { fetchModel(context, it, ::progress) }
                if (setup) {
                    when (result) {
                        null, is ModelDownloadResult.Success -> activateSetup(true)
                        ModelDownloadResult.NetworkError -> mutable.update { it.copy(setupError = WritingSetupError.NETWORK) }
                        ModelDownloadResult.InvalidFormat, ModelDownloadResult.HashMismatch ->
                            mutable.update { it.copy(setupError = WritingSetupError.INTEGRITY) }
                        ModelDownloadResult.CopyError -> mutable.update { it.copy(setupError = WritingSetupError.STORAGE) }
                    }
                    return@launch
                }
                val message = when (result) {
                    null, is ModelDownloadResult.Success -> {
                        if (activate) setEnabled(true)
                        R.string.pack_installed
                    }
                    ModelDownloadResult.NetworkError -> R.string.installed_dictionaries_download_network_error
                    ModelDownloadResult.InvalidFormat -> R.string.installed_models_download_invalid_format
                    ModelDownloadResult.HashMismatch -> R.string.installed_dictionaries_download_hash_mismatch
                    ModelDownloadResult.CopyError -> R.string.installed_dictionaries_download_failed
                }
                mutable.update { it.copy(message = message) }
            } finally {
                mutable.update { it.copy(transfer = null, packRevision = it.packRevision + 1) }
                reloadInstalled()
            }
        }
    }

    fun remove(pack: LanguagePack) {
        if (mutable.value.transfer != null || mutable.value.removing || pack.installed == null) return
        mutable.update { it.copy(removing = true) }
        scope.launch {
            val removed = withContext(Dispatchers.IO) { ModelRepositoryManager.deleteModel(context, pack.id) }
            val installed = withContext(Dispatchers.IO) { ModelRepositoryManager.listInstalledModels(context) }
            mutable.update {
                it.copy(installed = installed, removing = false,
                    message = if (removed) R.string.pack_removed else R.string.installed_models_uninstall_failed)
            }
        }
    }

    private fun reloadInstalled() {
        scope.launch {
            val installed = withContext(Dispatchers.IO) { ModelRepositoryManager.listInstalledModels(context) }
            mutable.update { it.copy(installed = installed) }
        }
    }
}
