package rocks.pkb.plektra.core.suggestions

import rocks.pkb.plektra.dictionaries.InstalledModel
import rocks.pkb.plektra.dictionaries.ModelRepositoryManager
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Disk scans and native loads run on workers. Only metadata and LRU updates hold [lock]. */
class MultiLanguageOnnxLmReranker(
    private val modelsRootDir: File,
    private val maxLoadedModels: Int = 2,
    private val intraOpThreads: Int = 2,
    private val clockNanos: () -> Long = System::nanoTime,
    private val onModelLoadRequested: ((String) -> Unit)? = null,
    private val rerankerFactory: (InstalledModel) -> ManagedReranker = { installed ->
        val inner = OnnxLmReranker(
            config = OnnxLmConfig(
                modelDir = installed.dir,
                intraOpThreads = intraOpThreads,
                supportedLanguages = installed.languages.toSet()
            ),
            clockNanos = clockNanos
        )
        OnnxManagedReranker(inner)
    }
) : ContextLanguageModelReranker, AutoCloseable {

    interface ManagedReranker : ContextLanguageModelReranker, AutoCloseable {
        val neuralCompletedCount: Long get() = 0L
        val deadlineFallbackCount: Long get() = 0L
        fun load(): Boolean
    }

    private class OnnxManagedReranker(private val delegate: OnnxLmReranker) : ManagedReranker {
        override val isReady: Boolean get() = delegate.isReady
        override val neuralCompletedCount: Long get() = delegate.neuralCompletedCount
        override val deadlineFallbackCount: Long get() = delegate.deadlineFallbackCount
        override fun load(): Boolean = delegate.load()
        override fun rerankCandidates(
            session: AnalysisSessionContext,
            typed: String,
            candidates: List<WordCorrectionCandidate>,
            deadlineMs: Long
        ): List<WordCorrectionCandidate> = delegate.rerankCandidates(session, typed, candidates, deadlineMs)

        override fun predictNextWords(
            session: AnalysisSessionContext,
            maxSuggestions: Int,
            multiWordPolicy: MultiWordSlotPolicy,
            deadlineMs: Long
        ): List<SuggestionResult> = delegate.predictNextWords(session, maxSuggestions, multiWordPolicy, deadlineMs)

        override fun close() = delegate.close()
    }

    private data class LoadedEntry(
        val model: InstalledModel,
        val reranker: ManagedReranker
    )

    private val lock = ReentrantLock()
    private val closed = AtomicBoolean(false)
    private val pending = mutableSetOf<String>()
    private val failed = mutableSetOf<String>()
    private val scanLock = ReentrantLock()
    private val loadLock = ReentrantLock()
    private var generation = 0L

    @Volatile
    private var installedModels: Map<String, InstalledModel> = emptyMap()
    private val loadedSessions = LinkedHashMap<String, LoadedEntry>(4, 0.75f, true)

    @Volatile
    override var isReady = false
        private set

    fun refreshCatalog(): List<InstalledModel> = scanLock.withLock {
        if (closed.get()) return emptyList()
        val discovered = ModelRepositoryManager.listInstalledModels(modelsRootDir)
        val byId = discovered.associateBy { it.id }
        val removed = lock.withLock {
            if (closed.get()) return emptyList()
            if (byId != installedModels) generation++
            failed.removeAll { byId[it] != installedModels[it] }
            installedModels = byId
            val stale = loadedSessions.values.filter { byId[it.model.id] != it.model }
            stale.forEach { loadedSessions.remove(it.model.id) }
            updateReadyFlagLocked()
            stale
        }
        removed.forEach { runCatching { it.reranker.close() } }
        discovered
    }

    fun loadForLocale(locale: Locale, extraLocales: List<Locale> = emptyList()): Boolean {
        if (closed.get()) return false
        if (installedModels.isEmpty()) refreshCatalog()
        val id = lock.withLock { targetLocked(locale, extraLocales) } ?: return false
        return loadModelById(id)
    }

    /** Warm each distinct bilingual package at most once without cycling through the LRU. */
    internal fun modelsForInputStyle(active: List<Locale>): List<String> = lock.withLock {
        active.mapNotNull { targetLocked(it, active) }.distinct().take(maxLoadedModels.coerceAtLeast(1))
    }

    // Serialize native initialization and release the LRU victim before allocating another model.
    fun loadModelById(modelId: String): Boolean = loadLock.withLock {
        try {
            if (closed.get()) return false
            if (installedModels.isEmpty()) refreshCatalog()
            val victim: LoadedEntry?
            val snapshot: Long
            val model = lock.withLock {
                if (closed.get() || modelId in failed) return false
                val installed = installedModels[modelId] ?: return false
                if (loadedSessions[modelId]?.reranker?.isReady == true) return true
                pending.add(modelId)
                snapshot = generation
                victim = loadedSessions.remove(modelId) ?: if (loadedSessions.size >= maxLoadedModels.coerceAtLeast(1)) {
                    loadedSessions.remove(loadedSessions.keys.first())
                } else null
                installed
            }
            victim?.let { runCatching { it.reranker.close() } }
            var candidate: ManagedReranker? = null
            val ready = runCatching {
                val created = rerankerFactory(model)
                candidate = created
                created.load() && created.isReady
            }.getOrDefault(false)
            val published = lock.withLock {
                if (closed.get() || generation != snapshot) {
                    false
                } else if (!ready) {
                    failed.add(modelId)
                    updateReadyFlagLocked()
                    false
                } else {
                    loadedSessions[modelId] = LoadedEntry(model, checkNotNull(candidate))
                    true
                }
            }
            if (!published) runCatching { candidate?.close() }
            published
        } finally {
            lock.withLock { pending.remove(modelId) }
        }
    }

    fun reloadAvailableModels(activeLocale: Locale? = null, extraLocales: List<Locale> = emptyList()): Boolean {
        refreshCatalog()
        return if (activeLocale == null) isReady else loadForLocale(activeLocale, extraLocales)
    }

    internal fun diagnostics(): String = lock.withLock {
        val loaded = loadedSessions.keys.joinToString(",").ifEmpty { "-" }
        "PlektraLM ready=$isReady loaded=$loaded " +
            "neuralCompletedCount=${loadedSessions.values.sumOf { it.reranker.neuralCompletedCount }} " +
            "deadlineFallbackCount=${loadedSessions.values.sumOf { it.reranker.deadlineFallbackCount }} " +
            "completedByModel=" + loadedSessions.values.joinToString(",") {
                "${it.model.id}=${it.reranker.neuralCompletedCount}"
            }.ifEmpty { "-" }
    }

    internal fun loadedModelIds(): Set<String> = lock.withLock { loadedSessions.keys.toSet() }
    internal fun installedModelIds(): Set<String> = installedModels.keys

    override fun rerankCandidates(
        session: AnalysisSessionContext,
        typed: String,
        candidates: List<WordCorrectionCandidate>,
        deadlineMs: Long
    ): List<WordCorrectionCandidate> {
        if (candidates.isEmpty() || !session.allowNeuralRerank) return candidates
        return infer(session, candidates) { it.rerankCandidates(session, typed, candidates, deadlineMs) }
    }

    override fun predictNextWords(
        session: AnalysisSessionContext,
        maxSuggestions: Int,
        multiWordPolicy: MultiWordSlotPolicy,
        deadlineMs: Long
    ): List<SuggestionResult> {
        if (maxSuggestions <= 0) return emptyList()
        return infer(session, emptyList()) { it.predictNextWords(session, maxSuggestions, multiWordPolicy, deadlineMs) }
    }

    private inline fun <T> infer(session: AnalysisSessionContext, baseline: T, run: (ManagedReranker) -> T): T {
        val id: String
        val entry = lock.withLock {
            if (!isReady || closed.get()) return baseline
            id = targetLocked(session.locale, session.extraLocales) ?: return baseline
            val loaded = loadedSessions[id]
            if (loaded == null && (onModelLoadRequested == null || !pending.add(id))) return baseline
            loaded
        }
        if (entry == null) {
            try {
                onModelLoadRequested?.invoke(id)
            } catch (_: Exception) {
                lock.withLock { pending.remove(id) }
            }
            return baseline
        }
        val result = run(entry.reranker)
        // An uninstall or replacement can complete while native inference is running.
        return lock.withLock {
            if (!closed.get() && loadedSessions[id] === entry) result else baseline
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val retired = lock.withLock {
            isReady = false
            val list = loadedSessions.values.toList()
            loadedSessions.clear()
            installedModels = emptyMap()
            pending.clear()
            list
        }
        retired.forEach { runCatching { it.reranker.close() } }
    }

    private fun updateReadyFlagLocked() {
        isReady = !closed.get() && installedModels.keys.any { it !in failed }
    }

    private fun targetLocked(locale: Locale, extras: List<Locale>): String? =
        selectModelIdForLanguage(locale.language, installedModels, extras, failed)

    companion object {
        internal fun selectModelIdForLanguage(
            lang: String,
            catalog: Map<String, InstalledModel>,
            extraLocales: List<Locale> = emptyList(),
            excluded: Set<String> = emptySet()
        ): String? {
            if (lang.isEmpty()) return null
            val matches = catalog.values.filter { it.id !in excluded && lang in it.languages }
            // For English, the first active partner takes precedence over unrelated packages.
            for (extra in extraLocales) {
                if (extra.language == lang) continue
                matches.filter { extra.language in it.languages }.minByOrNull { it.id }?.let { return it.id }
            }
            return matches.minWithOrNull(
                compareBy<InstalledModel> { it.languages.firstOrNull() != lang }
                    .thenBy { it.id != "de_en" }
                    .thenBy { it.id }
            )?.id
        }
    }
}
