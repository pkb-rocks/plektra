package rocks.pkb.plektra.core.suggestions

import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * IME lifecycle boundary. Detach synchronously, then close, extract and load in order off the UI
 * thread. A queued load always belongs to the router that requested it, even across a quick toggle.
 */
internal class ImeOnnxLmReranker(
    private val prepareModels: () -> File,
    private val createRouter: (File, (String) -> Unit) -> MultiLanguageOnnxLmReranker = { root, request ->
        MultiLanguageOnnxLmReranker(root, onModelLoadRequested = request)
    }
) : ContextLanguageModelReranker, AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor()
    private var closed = false
    @Volatile private var locales = emptyList<Locale>()
    @Volatile private var generation = 0L
    @Volatile private var current: MultiLanguageOnnxLmReranker? = null

    fun diagnostics() = current?.diagnostics()
        ?: "PlektraLM ready=false loaded=- neuralCompletedCount=0 deadlineFallbackCount=0 completedByModel=-"

    override val isReady: Boolean get() = current?.isReady == true

    @Synchronized
    fun update(active: List<Locale>, modelsChanged: Boolean = false) {
        if (closed || (!modelsChanged && active == locales)) return
        locales = active
        if (active.isEmpty() || modelsChanged) detach()
        if (active.isEmpty()) return
        val ticket = generation
        worker.execute {
            if (ticket != generation || active != locales) return@execute
            try {
                val router = current ?: run {
                    val root = prepareModels()
                    val created = createRouter(root) { id -> requestLoad(ticket, id) }
                    synchronized(this) {
                        if (ticket != generation) {
                            created.close()
                            return@execute
                        }
                        current = created
                    }
                    created.refreshCatalog()
                    created
                }
                for (id in router.modelsForInputStyle(active)) {
                    if (ticket != generation || active != locales) break
                    router.loadModelById(id)
                }
            } catch (_: Exception) {
                // Storage may become unavailable during handoff. Keep the offline path usable.
                synchronized(this) {
                    if (ticket == generation) {
                        locales = emptyList()
                        detach()
                    }
                }
            }
        }
    }

    @Synchronized
    private fun requestLoad(ticket: Long, id: String) {
        if (closed || ticket != generation) return
        val router = current ?: return
        worker.execute { if (ticket == generation) router.loadModelById(id) }
    }

    private fun detach() {
        generation++
        val old = current
        current = null
        if (old != null) worker.execute { old.close() }
    }

    override fun rerankCandidates(
        session: AnalysisSessionContext,
        typed: String,
        candidates: List<WordCorrectionCandidate>,
        deadlineMs: Long
    ): List<WordCorrectionCandidate> {
        val router = current ?: return candidates
        val result = router.rerankCandidates(session, typed, candidates, deadlineMs)
        return if (router === current) result else candidates
    }

    override fun predictNextWords(
        session: AnalysisSessionContext,
        maxSuggestions: Int,
        multiWordPolicy: MultiWordSlotPolicy,
        deadlineMs: Long
    ): List<SuggestionResult> {
        val router = current ?: return emptyList()
        val result = router.predictNextWords(session, maxSuggestions, multiWordPolicy, deadlineMs)
        return if (router === current) result else emptyList()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        detach()
        worker.shutdown()
    }
}

/** Recent unambiguous dictionary hits select the language and, for English, its bilingual partner. */
internal fun predictionLocales(
    context: String,
    dictionaries: List<Pair<Locale, DictionaryRepository>>
): List<Locale> {
    val active = dictionaries.map { it.first }
    if (active.size < 2 || dictionaries.any { !it.second.isReady }) return active
    val recent = linkedSetOf<Locale>()
    for (word in context.split(' ').takeLast(5).asReversed()) {
        if (word.length < 2) continue
        val match = dictionaries.singleOrNull { (_, dictionary) ->
            dictionary.getExactWordFrequency(word, usePersonalization = false) > 0
        } ?: continue
        recent.add(match.first)
        if (match.first.language != "en") break
    }
    return (recent + active).toList()
}
