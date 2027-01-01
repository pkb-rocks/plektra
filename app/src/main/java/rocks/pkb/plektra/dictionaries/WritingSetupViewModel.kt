package rocks.pkb.plektra.dictionaries

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rocks.pkb.plektra.PlektraApplication
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.WritingSetupSelection
import rocks.pkb.plektra.getAvailableInputStyleLocales
import java.io.File

internal enum class WritingSetupError { NETWORK, INTEGRITY, STORAGE }

internal data class WritingSetupState(
    val choices: List<String> = emptyList(),
    val selected: List<String> = emptyList(),
    val modelLanguages: List<String> = emptyList(),
    val localDictionaryLanguages: List<String> = emptyList(),
    val downloadBytes: Long = 0,
    val active: Boolean = false,
    val dictionariesOnly: Boolean = false,
    val loading: Boolean = true,
    val transfer: PackTransfer? = null,
    val error: WritingSetupError? = null
)

/** Prefer the first writing language, then its first selected partner, just like the IME. */
internal fun recommendedPack(
    installed: List<InstalledModel>,
    catalog: List<ModelItem>,
    dictionaries: List<DictionaryItem>,
    files: Set<String>,
    selected: List<String>
): LanguagePack? = languagePacks(installed, catalog, dictionaries, files, selected)
    .filter { pack ->
        pack.matchesStyle && pack.languages.size <= 2 && pack.languages.all {
            "${it}_base.dict" in files || "${it}_base.dict" == pack.dictionary?.filename
        }
    }
    .minWithOrNull(
        compareBy<LanguagePack> { pack -> pack.languages.minOf { selected.indexOf(it) } }
            .thenByDescending { it.languages.size }
            .thenBy { pack -> pack.languages.maxOf { selected.indexOf(it) } }
            .thenByDescending { it.installed != null }
            .thenBy { it.id }
    )
    // Setup uses existing weights. Only advanced management offers replacement downloads.
    ?.let { if (it.installed != null) it.copy(available = null) else it }

private data class SetupInventory(
    val choices: List<String>,
    val installed: List<InstalledModel>,
    val catalog: List<ModelItem>,
    val dictionaries: List<DictionaryItem>,
    val files: Set<String>
) {
    companion object {
        // The APK includes exact release URLs, byte counts and digests. Until the user opts in,
        // setup only reads local data, including any newer catalog already loaded in management.
        fun read(context: Context, models: List<ModelItem>): SetupInventory {
            val installed = ModelRepositoryManager.listInstalledModels(context)
            val catalog = models.ifEmpty { ModelRepositoryManager.offlineCatalog(context).items }
            val choices = (catalog.flatMap { it.languages } + installed.flatMap { it.languages } +
                getAvailableInputStyleLocales(context).map { it.substringBefore('-').substringBefore('_') })
                .filter { it.length in 2..3 && it.all(Char::isLetter) }.distinct()
            val files = context.assets.list("common/dictionaries_serialized").orEmpty().toMutableSet()
            File(context.filesDir, "dictionaries_serialized/custom").listFiles().orEmpty()
                .filter { it.isFile && it.length() > 0 }.mapTo(files) { it.name }
            return SetupInventory(choices, installed, catalog, DictionaryRepositoryManager.offlineCatalog(context).items, files)
        }
    }
}

internal class WritingSetupViewModel(
    private val app: Application,
    private val packs: LanguagePackStore
) : AndroidViewModel(app) {
    constructor(application: Application) : this(application, (application as PlektraApplication).languagePacks)

    private val mutable = MutableStateFlow(WritingSetupState())
    val state = mutable.asStateFlow()
    private var inventory: SetupInventory? = null
    private var recommendation: LanguagePack? = null
    private var scan: Job? = null

    init {
        viewModelScope.launch {
            var busy = false
            var revision = packs.state.value.packRevision
            packs.state.collect { packState ->
                val changed = revision != packState.packRevision
                revision = packState.packRevision
                val wasBusy = busy
                busy = packState.transfer != null || packState.removing || packState.dictionaryProgress.isNotEmpty()
                when {
                    packState.transfer != null -> mutable.value = mutable.value.copy(
                        transfer = packState.transfer,
                        modelLanguages = recommendation?.takeIf { it.id == packState.transfer.id }?.languages.orEmpty(),
                        error = null
                    )
                    busy -> mutable.value = mutable.value.copy(loading = true, modelLanguages = emptyList())
                    wasBusy || changed -> reload()
                }
            }
        }
        onResume()
    }

    fun onResume() {
        if (scan?.isActive == true || (inventory != null && packs.state.value.transfer != null)) return
        reload()
    }

    private fun reload() {
        scan?.cancel()
        mutable.value = WritingSetupState(transfer = packs.state.value.transfer)
        scan = viewModelScope.launch {
            val data = withContext(Dispatchers.IO) { SetupInventory.read(app, packs.state.value.catalog) }
            inventory = data
            render(WritingSetupSelection.read(app, data.choices))
        }
    }

    private fun render(selected: List<String>) {
        val data = inventory ?: return
        val pack = recommendedPack(data.installed, data.catalog, data.dictionaries, data.files, selected)
        recommendation = pack
        val current = packs.state.value
        val engineEnabled = SettingsManager.isExperimentalSuggestionsEnabled(app)
        val neural = SettingsManager.getNeuralLmRerankEnabled(app)
        val blocked = current.removing || current.dictionaryProgress.isNotEmpty()
        mutable.value = WritingSetupState(
            choices = (data.choices + selected).distinct(),
            selected = selected,
            modelLanguages = pack?.takeIf {
                !blocked && (current.transfer == null || current.transfer.id == it.id)
            }?.languages.orEmpty(),
            localDictionaryLanguages = selected.filter { "${it}_base.dict" in data.files },
            downloadBytes = pack?.downloadBytes ?: 0L,
            active = engineEnabled && neural && pack?.installed != null && pack.downloadBytes == 0L,
            dictionariesOnly = engineEnabled && !neural,
            loading = blocked,
            transfer = current.transfer,
            error = current.setupError
        )
    }

    private fun canChange() = !mutable.value.loading && packs.state.value.transfer == null

    fun toggle(language: String) {
        val current = mutable.value
        if (!canChange() || language !in current.choices) return
        val selected = if (language in current.selected) current.selected - language else current.selected + language
        if (selected.isEmpty()) return
        WritingSetupSelection.select(app, selected)
        packs.dismissSetupError()
        render(selected)
    }

    fun install() {
        val pack = recommendation ?: return
        if (!canChange() || mutable.value.active) return
        packs.install(pack, setup = true)
        if (pack.downloadBytes == 0L) render(mutable.value.selected)
    }

    fun useDictionaries() {
        if (!canChange()) return
        packs.activateSetup(neural = false)
        render(mutable.value.selected)
    }

    fun cancel() {
        packs.cancel()
    }
}
