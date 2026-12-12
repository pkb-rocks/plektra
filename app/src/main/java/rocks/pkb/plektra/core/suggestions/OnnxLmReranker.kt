package rocks.pkb.plektra.core.suggestions

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.exp
import kotlin.math.ln

/**
 * Configuration for sideloaded local ONNX KV-Cache models (no model blobs checked into Git).
 */
data class OnnxLmConfig(
    val modelDir: File,
    val tokenizerFile: File = File(modelDir, "tokenizer.json"),
    val kvPrefillFile: File? = null,
    val kvDecodeFile: File? = null,
    val statelessFallbackFile: File? = null,
    val intraOpThreads: Int = 2,
    val maxContextTokens: Int = 64,
    val maxRerankCandidates: Int = 3,
    val maxCachedSessions: Int = 4,
    val supportedLanguages: Set<String> = setOf("de", "en")
)

/**
 * Production Phase-2 ONNX Runtime KV-Cache INT8 implementation of [ContextLanguageModelReranker].
 *
 * Key guarantees:
 * - Zero bundled model blobs: loads cleanly from a local sideload directory; if files are absent,
 *   [isReady] is false and all calls degrade to Phase-1 fastpath with 0 ms overhead.
 * - True KV-Cache prefix sharing: runs `prefill(context)` ONCE per context (cached per isolated
 *   `sessionId`), then scores `[typed]` + candidates using only incremental 1-token `decode` steps.
 * - Strict `deadlineMs` budget check before prefill and before every candidate/decode step
 *   (falling back cleanly to Phase-1 fastpath on timeout -> 0% suggestion jumping).
 * - Native memory safety: cached KV tensors are stored as pure JVM [FloatArray]s; all native
 *   [OnnxTensor] and [OrtSession.Result] handles are closed immediately inside `try/finally`.
 */
class OnnxLmReranker(
    private val config: OnnxLmConfig,
    private val clockNanos: () -> Long = System::nanoTime
) : ContextLanguageModelReranker, AutoCloseable {

    private data class TensorBlob(
        val data: FloatArray,
        val shape: LongArray
    )

    private data class KvState(
        val lastLogits: FloatArray,
        val kvBlobs: List<TensorBlob>
    )

    private data class CachedSessionPrefix(
        val tokenIds: IntArray,
        val state: KvState
    )

    internal val stateLock = ReentrantLock()
    private val closed = AtomicBoolean(false)
    private val neuralCompletedCounter = AtomicLong(0L)
    private val deadlineFallbackCounter = AtomicLong(0L)

    // Per model, guarded by stateLock. Only full interactive stateless batches participate.
    private var slowFourWordRuns = 0
    private var pauseStartedNs = 0L

    val neuralCompletedCount: Long
        get() = neuralCompletedCounter.get()

    val deadlineFallbackCount: Long
        get() = deadlineFallbackCounter.get()

    fun resetMetrics() {
        neuralCompletedCounter.set(0L)
        deadlineFallbackCounter.set(0L)
    }

    private var env: OrtEnvironment? = null
    private var prefillSession: OrtSession? = null
    private var decodeSession: OrtSession? = null
    private var statelessSession: OrtSession? = null
    private var tokenizer: ByteLevelBpeTokenizer? = null
    private var kvInputNames: List<String> = emptyList()
    private var numLayers: Int = 0

    // Session-isolated KV prefix cache (sessionId -> last prefilled context)
    private val sessionCache = object : LinkedHashMap<String, CachedSessionPrefix>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedSessionPrefix>?): Boolean {
            return size > config.maxCachedSessions
        }
    }

    @Volatile
    override var isReady: Boolean = false
        private set

    val isKvCacheActive: Boolean
        get() = prefillSession != null && decodeSession != null && numLayers > 0

    /**
     * Loads tokenizer and ONNX Runtime sessions from [OnnxLmConfig.modelDir].
     * Returns true if ready, false if model files are missing or load fails (safe Phase-1 fallback).
     */
    fun load(): Boolean = withStateLock {
        if (closed.get()) return false
        if (isReady) return true

        val tokFile = config.tokenizerFile
        if (!tokFile.isFile) return false

        val prefillFile = config.kvPrefillFile ?: findMatchingFile(config.modelDir, "_kv_prefill_int8.onnx")
        val decodeFile = config.kvDecodeFile ?: findMatchingFile(config.modelDir, "_kv_decode_int8.onnx")
        val statelessFile = config.statelessFallbackFile
            ?: findMatchingFile(config.modelDir, "model_qint8_perchannel_nolmhead.onnx")
            ?: findMatchingFile(config.modelDir, "_stateless_int8.onnx")

        if ((prefillFile == null || decodeFile == null) && statelessFile == null) {
            return false
        }

        return try {
            val loadedTok = ByteLevelBpeTokenizer.fromFile(tokFile)
            require(loadedTok.coversByteAlphabet())
            val ortEnv = OrtEnvironment.getEnvironment()
            env = ortEnv
            tokenizer = loadedTok
            // A last-row-only export cannot score multi-token corrections.
            val ids = loadedTok.encode("Hello world!")
            require(ids.size >= 2 && loadedTok.unkTokenId !in ids)
            OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(config.intraOpThreads.coerceIn(1, 4))
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)

                // Attempt KV-cache pair first with strict scoped resource ownership.
                // Any exception during KV load cleans up partial sessions and falls through to stateless.
                if (prefillFile != null && prefillFile.isFile && decodeFile != null && decodeFile.isFile) {
                    var localPrefill: OrtSession? = null
                    var localDecode: OrtSession? = null
                    try {
                        localPrefill = ortEnv.createSession(prefillFile.absolutePath, opts)
                        localDecode = ortEnv.createSession(decodeFile.absolutePath, opts)
                        val pastNames = localDecode.inputNames.filter { it.startsWith("past_") }
                        val layers = pastNames.size / 2
                        val hasValidInputs = localPrefill.inputNames.contains("input_ids") &&
                            localDecode.inputNames.contains("input_ids") &&
                            layers > 0 &&
                            (0 until layers).all { i ->
                                localDecode.inputNames.contains("past_k_$i") &&
                                    localDecode.inputNames.contains("past_v_$i")
                            }
                        val hasValidOutputs = localPrefill.outputNames.size >= 1 + layers * 2 &&
                            localDecode.outputNames.size >= 1 + layers * 2
                        if (hasValidInputs && hasValidOutputs) {
                            val orderedNames = ArrayList<String>(layers * 2)
                            for (i in 0 until layers) {
                                orderedNames.add("past_k_$i")
                                orderedNames.add("past_v_$i")
                            }
                            prefillSession = localPrefill
                            decodeSession = localDecode
                            kvInputNames = orderedNames
                            numLayers = layers
                            val prefix = requireNotNull(runKvPrefill(ids, Long.MAX_VALUE))
                            requireNotNull(runKvDecodeStep(prefix.kvBlobs, ids.last(), Long.MAX_VALUE))
                            localPrefill = null
                            localDecode = null
                        }
                    } catch (_: Throwable) {
                        prefillSession = null
                        decodeSession = null
                        kvInputNames = emptyList()
                        numLayers = 0
                    } finally {
                        runCatching { localPrefill?.close() }
                        runCatching { localDecode?.close() }
                    }
                }

                // Stateless fallback if KV-cache pair was absent or failed to load/validate.
                if (prefillSession == null && statelessFile != null && statelessFile.isFile) {
                    var localStateless: OrtSession? = null
                    try {
                        opts.setCPUArenaAllocator(false)
                        localStateless = ortEnv.createSession(statelessFile.absolutePath, opts)
                        if (localStateless.inputNames.contains("input_ids")) {
                            statelessSession = localStateless
                            localStateless = null
                        }
                    } catch (_: Throwable) {
                        // Safe degradation to Phase-1 baseline
                    } finally {
                        runCatching { localStateless?.close() }
                    }
                }
            }

            if (closed.get()) {
                closeInternal()
                false
            } else if (prefillSession != null || statelessSession != null) {
                if (!isKvCacheActive) {
                    withStatelessLogits(ids) { buffer, _ ->
                        while (buffer.hasRemaining()) require(buffer.get().isFinite())
                    }
                }
                isReady = !closed.get()
                isReady
            } else {
                closeInternal()
                false
            }
        } catch (_: Throwable) {
            closeInternal()
            false
        }
    }

    private fun isSupportedLocale(locale: Locale): Boolean {
        val lang = locale.language.lowercase(Locale.ROOT)
        return lang.isNotEmpty() && lang in config.supportedLanguages
    }

    override fun rerankCandidates(
        session: AnalysisSessionContext,
        typed: String,
        candidates: List<WordCorrectionCandidate>,
        deadlineMs: Long
    ): List<WordCorrectionCandidate> {
        if (!session.allowNeuralRerank || !isReady || closed.get() || candidates.isEmpty() || !isSupportedLocale(session.locale)) return candidates
        if (deadlineMs <= 2L) {
            deadlineFallbackCounter.incrementAndGet()
            return candidates
        }
        val startNs = clockNanos()
        val deadlineNs = startNs + deadlineMs * 1_000_000L
        val lockBudgetNs = (deadlineNs - clockNanos() - 2_000_000L).coerceAtLeast(1L)
        val acquired = try {
            stateLock.tryLock(lockBudgetNs, TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!acquired) {
            deadlineFallbackCounter.incrementAndGet()
            return candidates
        }
        try {
            if (!isReady || closed.get()) return candidates
            val tok = tokenizer ?: return candidates
            if (clockNanos() >= deadlineNs - 2_000_000L) {
                deadlineFallbackCounter.incrementAndGet()
                return candidates
            }

            val toScore = candidates.take(config.maxRerankCandidates)
            val tail = candidates.drop(toScore.size)

            // CPU Run() shares only the immutable model. Each word owns its tensors and logits.
            // Keep KV state and custom batches larger than the pool on the original serial path.
            val parallel = statelessSession != null && !isKvCacheActive &&
                toScore.size in 1 until StatelessWordScorer.WIDTH
            val trackFour = parallel && toScore.size == 3 && deadlineMs <= 65L
            val scoringStartNs = if (trackFour) clockNanos() else 0L
            if (trackFour && slowFourWordRuns == 3) {
                if (scoringStartNs - pauseStartedNs < 5_000_000_000L) return candidates
                slowFourWordRuns = 0
            }
            val scores = if (parallel) {
                StatelessWordScorer.score(listOf(typed) + toScore.map { it.word }) { word ->
                    if (closed.get()) null
                    else scoreWordWithDeadline(session.sessionId, session.precedingText, word, tok, deadlineNs)
                } ?: run {
                    deadlineFallbackCounter.incrementAndGet()
                    return candidates
                }
            } else null
            val typedScore = scores?.get(0)
                ?: scoreWordWithDeadline(session.sessionId, session.precedingText, typed, tok, deadlineNs)
            val scoredAtNs = clockNanos()
            if (typedScore == null || scoredAtNs > deadlineNs) {
                // A shortened budget or time spent acquiring the lock is not evidence of slow inference.
                if (trackFour && scores != null && !closed.get() && !Thread.currentThread().isInterrupted &&
                    scoredAtNs - scoringStartNs >= 65_000_000L
                ) {
                    slowFourWordRuns++
                    if (slowFourWordRuns == 3) pauseStartedNs = scoredAtNs
                }
                deadlineFallbackCounter.incrementAndGet()
                return candidates
            }

            val scored = ArrayList<Pair<Double, WordCorrectionCandidate>>(toScore.size)
            for (cand in toScore) {
                // Only reserve time for a forward that has yet to start.
                if (scores == null && clockNanos() >= deadlineNs - 1_500_000L) {
                    deadlineFallbackCounter.incrementAndGet()
                    return candidates
                }
                val candScore = scores?.get(scored.size + 1)
                    ?: scoreWordWithDeadline(session.sessionId, session.precedingText, cand.word, tok, deadlineNs)
                if (candScore == null || clockNanos() > deadlineNs) {
                    deadlineFallbackCounter.incrementAndGet()
                    return candidates
                }
                val lmDelta = candScore - typedScore

                val calibrated = calibrateWithLm(typed, cand, lmDelta, session.keyboardLayout)
                val rankKey = lmDelta + 0.30 * cand.score - 1.1 * (cand.distance - 1)
                scored.add(rankKey to calibrated)
            }

            scored.sortByDescending { it.first }
            val result = scored.map { it.second } + tail
            // Include sorting and any concurrent close in the final publication gate.
            if (closed.get() || Thread.currentThread().isInterrupted || clockNanos() > deadlineNs) {
                deadlineFallbackCounter.incrementAndGet()
                return candidates
            }

            if (trackFour) slowFourWordRuns = 0
            neuralCompletedCounter.incrementAndGet()
            return result
        } catch (_: Exception) {
            deadlineFallbackCounter.incrementAndGet()
            return candidates
        } finally {
            releaseStateLock()
        }
    }

    override fun predictNextWords(
        session: AnalysisSessionContext,
        maxSuggestions: Int,
        multiWordPolicy: MultiWordSlotPolicy,
        deadlineMs: Long
    ): List<SuggestionResult> {
        if (!isReady || closed.get() || maxSuggestions <= 0 || !isSupportedLocale(session.locale)) return emptyList()
        if (deadlineMs <= 3L) {
            deadlineFallbackCounter.incrementAndGet()
            return emptyList()
        }
        val startNs = clockNanos()
        val deadlineNs = startNs + deadlineMs * 1_000_000L
        val lockBudgetNs = (deadlineNs - clockNanos() - 2_000_000L).coerceAtLeast(1L)
        val acquired = try {
            stateLock.tryLock(lockBudgetNs, TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!acquired) {
            deadlineFallbackCounter.incrementAndGet()
            return emptyList()
        }
        try {
            if (!isReady || closed.get()) return emptyList()
            val tok = tokenizer ?: return emptyList()
            val ctxClean = session.precedingText.trimEnd()
            if (ctxClean.isEmpty()) return emptyList()
            if (clockNanos() >= deadlineNs - 2_000_000L) {
                deadlineFallbackCounter.incrementAndGet()
                return emptyList()
            }

            val predictionText = if (session.locale.language == "en" && "de" in config.supportedLanguages &&
                session.extraLocales.any { it.language == "de" }
            ) englishPredictionContext(ctxClean, tok) else ctxClean
            val rawIds = tok.encode(predictionText)
            if (rawIds.isEmpty()) return emptyList()
            val ctxIds = if (rawIds.size > config.maxContextTokens) {
                rawIds.copyOfRange(rawIds.size - config.maxContextTokens, rawIds.size)
            } else {
                rawIds
            }
            // Prefill requires seq >= 2 for dynamic axis compatibility
            val prefillIds = if (ctxIds.size == 1) intArrayOf(tok.bosTokenId, ctxIds[0]) else ctxIds

            val kvState: KvState?
            val lastLogits: FloatArray
            if (isKvCacheActive) {
                kvState = getOrPrefillKvState(session.sessionId, prefillIds, deadlineNs)
                if (kvState == null || clockNanos() > deadlineNs) {
                    deadlineFallbackCounter.incrementAndGet()
                    return emptyList()
                }
                lastLogits = kvState.lastLogits
            } else {
                kvState = null
                val stLogits = runStatelessLastLogits(prefillIds, deadlineNs)
                if (stLogits == null || clockNanos() > deadlineNs) {
                    deadlineFallbackCounter.incrementAndGet()
                    return emptyList()
                }
                lastLogits = stLogits
            }

            val probs = softmax(lastLogits)
            val topWords = extractTopWholeWords(probs, tok, topK = 40, limit = maxSuggestions)
            if (topWords.isEmpty()) return emptyList()

            val oneWordResults = topWords.map { (word, prob, _) ->
                SuggestionResult(
                    candidate = word,
                    distance = 0,
                    score = prob,
                    source = SuggestionSource.MAIN,
                    kind = SuggestionKind.NEXT_WORD
                )
            }

            // Confidence-gated 2- to 3-word rollout in Slot 2 ONLY (Slot 0 & 1 strictly 1-word!)
            var phraseCandidate: SuggestionResult? = null
            val first = topWords.first()
            if (
                multiWordPolicy.enabled &&
                maxSuggestions >= 3 &&
                kvState != null &&
                oneWordResults.size >= 2 &&
                first.second >= multiWordPolicy.minFirstWordProb &&
                clockNanos() < deadlineNs - 6_000_000L
            ) {
                phraseCandidate = rolloutGreedyPhrase(
                    baseState = kvState,
                    firstWord = first.first,
                    firstTokenId = first.third,
                    tok = tok,
                    policy = multiWordPolicy,
                    deadlineNs = deadlineNs
                )
            }

            // Final post-inference deadline gate: never return a late neural prediction!
            if (clockNanos() > deadlineNs) {
                deadlineFallbackCounter.incrementAndGet()
                return emptyList()
            }

            neuralCompletedCounter.incrementAndGet()
            return MultiWordSlotComposer.composeNextWordSlots(
                oneWordCandidates = oneWordResults,
                phraseCandidate = phraseCandidate,
                policy = multiWordPolicy,
                maxSuggestions = maxSuggestions,
                locale = session.locale
            )
        } catch (_: Exception) {
            deadlineFallbackCounter.incrementAndGet()
            return emptyList()
        } finally {
            releaseStateLock()
        }
    }

    private fun rolloutGreedyPhrase(
        baseState: KvState,
        firstWord: String,
        firstTokenId: Int,
        tok: ByteLevelBpeTokenizer,
        policy: MultiWordSlotPolicy,
        deadlineNs: Long
    ): SuggestionResult? {
        // Advance KV-cache by the first word's token
        var curState = runKvDecodeStep(baseState.kvBlobs, firstTokenId, deadlineNs) ?: return null
        val phraseWords = ArrayList<String>(3)
        phraseWords.add(firstWord)
        var phraseProb = 1.0

        for (wIdx in 1..2) {
            if (clockNanos() >= deadlineNs - 3_000_000L) break
            val probs = softmax(curState.lastLogits)
            val nextWord = extractTopWholeWords(probs, tok, topK = 16, limit = 1).firstOrNull() ?: break
            if (nextWord.second < policy.minContinuationProb) break

            val candidatePhrase = (phraseWords + nextWord.first).joinToString(" ")
            val maxChars = policy.maxPhraseChars.coerceIn(1, MultiWordSlotComposer.HARD_MAX_PHRASE_CHARS)
            if (candidatePhrase.length > maxChars) break

            phraseWords.add(nextWord.first)
            phraseProb *= nextWord.second

            if (wIdx == 1 && clockNanos() < deadlineNs - 3_000_000L) {
                curState = runKvDecodeStep(curState.kvBlobs, nextWord.third, deadlineNs) ?: break
            }
        }

        if (phraseWords.size < 2) return null
        return SuggestionResult(
            candidate = phraseWords.joinToString(" "),
            distance = 0,
            score = phraseProb,
            source = SuggestionSource.MAIN,
            kind = SuggestionKind.NEXT_WORD
        )
    }

    internal fun calibrateWithLm(
        typed: String,
        cand: WordCorrectionCandidate,
        lmDelta: Double,
        keyboardLayout: String
    ): WordCorrectionCandidate {
        // Context may change display order, never lift a keyboard or compound veto.
        if (cand.autoReplaceBlocked || !cand.keyboardPlausible) {
            return cand.copy(
                confidence = if (lmDelta >= 1.0) 0.55 else 0.35,
                keyboardPlausible = false,
                origin = CandidateOrigin.LM_RERANKED
            )
        }
        if (cand.origin == CandidateOrigin.ORTHOGRAPHIC_VARIANT) {
            val conf = if (lmDelta >= -0.5) 0.93 else 0.72
            return cand.copy(confidence = conf, origin = CandidateOrigin.LM_RERANKED)
        }

        val low = typed.lowercase(Locale.GERMAN)
        val candLow = cand.word.lowercase(Locale.GERMAN)
        val leadingMismatch = low.isNotEmpty() && candLow.isNotEmpty() && low[0] != candLow[0]
        val lenChanged = low.length != candLow.length
        val prox = GermanCompoundAnalyzer.editProximityBonus(low, candLow, cand.distance, keyboardLayout)
        val distantSub = cand.distance == 1 && !lenChanged && prox < 0.5
        val isCapitalizedOov = typed.isNotEmpty() && typed[0].isUpperCase()

        // Hard OOD & Kofferwort protection: NEVER silently auto-replace leading-char mismatches,
        // distant non-adjacent substitutions, or dist >= 2 (suggestion strip only!).
        if (leadingMismatch || distantSub || cand.distance >= 2) {
            return cand.copy(
                confidence = if (lmDelta >= 2.0) 0.55 else 0.35,
                keyboardPlausible = false,
                origin = CandidateOrigin.LM_RERANKED
            )
        }

        // Short OOV words (<= 9 chars: chat names, abbreviations, slang, Kofferworte):
        // ONLY allow same-length nearby/transposition or repeated-char edits with strong LM confirmation;
        // capitalized short OOV words (proper nouns/Kofferworte) stay strictly guarded.
        if (low.length <= 9) {
            val minMargin = when {
                isCapitalizedOov && !lenChanged -> 6.5
                isCapitalizedOov -> Double.POSITIVE_INFINITY
                !lenChanged -> 3.0
                else -> 4.5 // repeated-char edit only
            }
            val newConf = if (lmDelta >= minMargin) {
                (0.82 + (lmDelta - minMargin) * 0.025).coerceAtMost(0.95)
            } else if (lmDelta >= 1.0) {
                0.55
            } else {
                0.35
            }
            return cand.copy(
                confidence = newConf,
                keyboardPlausible = cand.keyboardPlausible && (newConf >= 0.78),
                origin = CandidateOrigin.LM_RERANKED
            )
        }

        val minMargin = if (lenChanged) 2.6 else 1.8
        val newConf = if (lmDelta >= minMargin) {
            (0.81 + (lmDelta - minMargin) * 0.025).coerceAtMost(0.96)
        } else if (lmDelta >= 1.0) {
            0.58
        } else {
            0.38
        }
        return cand.copy(
            confidence = newConf,
            keyboardPlausible = cand.keyboardPlausible && newConf >= 0.78,
            origin = CandidateOrigin.LM_RERANKED
        )
    }

    private fun scoreWordWithDeadline(
        sessionId: String,
        context: String,
        word: String,
        tok: ByteLevelBpeTokenizer,
        deadlineNs: Long
    ): Double? {
        if (clockNanos() >= deadlineNs - 1_500_000L) return null
        val (fullIds, ctxLen) = tok.wordTokenSpan(context, word, config.maxContextTokens)
        if (fullIds.isEmpty() || ctxLen <= 0 || ctxLen >= fullIds.size) return null

        // KV-Cache path: prefill context ONCE (or hit cache!), then decode only word tokens!
        if (isKvCacheActive && ctxLen >= 2) {
            val ctxPrefix = fullIds.copyOfRange(0, ctxLen)
            val baseState = getOrPrefillKvState(sessionId, ctxPrefix, deadlineNs) ?: return null
            var curLogits = baseState.lastLogits
            var curKv = baseState.kvBlobs
            var totalLogProb = logProbOf(curLogits, fullIds[ctxLen])

            for (pos in (ctxLen + 1) until fullIds.size) {
                if (clockNanos() >= deadlineNs - 1_000_000L) return null
                val nextState = runKvDecodeStep(curKv, fullIds[pos - 1], deadlineNs) ?: return null
                curLogits = nextState.lastLogits
                curKv = nextState.kvBlobs
                totalLogProb += logProbOf(curLogits, fullIds[pos])
            }
            return totalLogProb
        }

        // Stateless fallback (also handles 1-token context where KV prefill dynamic dim requires >= 2)
        if (statelessSession == null) return scoreViaSinglePrefill(fullIds, ctxLen, deadlineNs)
        return withStatelessLogits(fullIds, deadlineNs) { logits, vocabSize ->
            val row = FloatArray(vocabSize)
            logits.position((ctxLen - 1) * vocabSize)
            var sum = 0.0
            for (pos in ctxLen until fullIds.size) {
                logits.get(row)
                sum += logProbOf(row, fullIds[pos])
            }
            sum.takeIf { it.isFinite() }
        }
    }

    private inline fun <T> withStatelessLogits(
        ids: IntArray,
        deadlineNs: Long? = null,
        read: (FloatBuffer, Int) -> T
    ): T? {
        val session = checkNotNull(statelessSession)
        val vocabSize = checkNotNull(tokenizer).vocabSize
        val input = LongBuffer.wrap(LongArray(ids.size) { ids[it].toLong() })
        val length = ids.size.toLong()
        OnnxTensor.createTensor(checkNotNull(env), input, longArrayOf(1L, length)).use { tensor ->
            val inputs = mapOf("input_ids" to tensor)
            if ((deadlineNs != null && clockNanos() >= deadlineNs) || closed.get()) return null
            session.run(inputs).use { result ->
                val logits = result[0] as OnnxTensor
                require(logits.info.shape.contentEquals(longArrayOf(1L, length, vocabSize.toLong())))
                return read(logits.floatBuffer, vocabSize)
            }
        }
    }

    private fun runStatelessLastLogits(ctxIds: IntArray, deadlineNs: Long): FloatArray? {
        if (clockNanos() >= deadlineNs - 2_000_000L) return null
        return withStatelessLogits(ctxIds, deadlineNs) { logits, vocabSize ->
            logits.position((ctxIds.size - 1) * vocabSize)
            FloatArray(vocabSize).also { logits.get(it) }.takeIf { row -> row.all { it.isFinite() } }
        }
    }

    private fun scoreViaSinglePrefill(fullIds: IntArray, ctxLen: Int, deadlineNs: Long): Double? {
        // Pad a one-token context with the start token to meet the minimum prefill length.
        val tok = tokenizer ?: return null
        val padded = if (ctxLen < 2) {
            val arr = IntArray(fullIds.size + 1)
            arr[0] = tok.bosTokenId
            fullIds.copyInto(arr, destinationOffset = 1)
            arr
        } else {
            fullIds
        }
        val adjCtxLen = if (ctxLen < 2) ctxLen + 1 else ctxLen
        val baseState = runKvPrefill(padded.copyOfRange(0, adjCtxLen), deadlineNs) ?: return null
        var curLogits = baseState.lastLogits
        var curKv = baseState.kvBlobs
        var total = logProbOf(curLogits, padded[adjCtxLen])
        for (pos in (adjCtxLen + 1) until padded.size) {
            if (clockNanos() >= deadlineNs - 1_000_000L) return null
            val nxt = runKvDecodeStep(curKv, padded[pos - 1], deadlineNs) ?: return null
            curLogits = nxt.lastLogits
            curKv = nxt.kvBlobs
            total += logProbOf(curLogits, padded[pos])
        }
        return total
    }

    private fun getOrPrefillKvState(sessionId: String, ctxIds: IntArray, deadlineNs: Long): KvState? {
        val cached = sessionCache[sessionId]
        if (cached != null && cached.tokenIds.contentEquals(ctxIds)) {
            return cached.state
        }
        // Incremental 1-token cache extension when user just typed 1 new token!
        if (
            cached != null &&
            ctxIds.size == cached.tokenIds.size + 1 &&
            cached.tokenIds.indices.all { cached.tokenIds[it] == ctxIds[it] }
        ) {
            val extended = runKvDecodeStep(cached.state.kvBlobs, ctxIds.last(), deadlineNs)
            if (extended != null) {
                sessionCache[sessionId] = CachedSessionPrefix(ctxIds.copyOf(), extended)
                return extended
            }
        }
        val fresh = runKvPrefill(ctxIds, deadlineNs) ?: return null
        sessionCache[sessionId] = CachedSessionPrefix(ctxIds.copyOf(), fresh)
        return fresh
    }

    private fun runKvPrefill(ctxIds: IntArray, deadlineNs: Long): KvState? {
        if (clockNanos() >= deadlineNs - 1_500_000L) return null
        val pSess = prefillSession ?: return null
        val ortEnv = env ?: return null
        val inputArr = LongArray(ctxIds.size) { ctxIds[it].toLong() }
        OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(inputArr), longArrayOf(1L, ctxIds.size.toLong())).use { inTensor ->
            pSess.run(mapOf("input_ids" to inTensor)).use { result ->
                return extractKvState(result)
            }
        }
    }

    private fun runKvDecodeStep(pastBlobs: List<TensorBlob>, tokenId: Int, deadlineNs: Long): KvState? {
        if (clockNanos() >= deadlineNs - 1_000_000L) return null
        val dSess = decodeSession ?: return null
        val ortEnv = env ?: return null
        val tensorsToClose = ArrayList<OnnxTensor>(pastBlobs.size + 1)
        return try {
            val feed = HashMap<String, OnnxTensor>(pastBlobs.size + 1)
            val tokTensor = OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(longArrayOf(tokenId.toLong())), longArrayOf(1L, 1L))
            tensorsToClose.add(tokTensor)
            feed["input_ids"] = tokTensor
            for (i in kvInputNames.indices) {
                val blob = pastBlobs[i]
                val t = OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(blob.data), blob.shape)
                tensorsToClose.add(t)
                feed[kvInputNames[i]] = t
            }
            dSess.run(feed).use { result ->
                extractKvState(result)
            }
        } finally {
            for (t in tensorsToClose) {
                try { t.close() } catch (_: Throwable) {}
            }
        }
    }

    private fun extractKvState(result: OrtSession.Result): KvState {
        val logitsTensor = result[0] as OnnxTensor
        val logitsBuf = logitsTensor.floatBuffer
        val shapeInfo = logitsTensor.info.shape
        val vocabSize = checkNotNull(tokenizer).vocabSize
        require(shapeInfo.size == 3 && shapeInfo[0] == 1L && shapeInfo[2] == vocabSize.toLong())
        val lastLogits = FloatArray(vocabSize)
        val totalFloats = logitsBuf.remaining()
        logitsBuf.position(totalFloats - vocabSize)
        logitsBuf.get(lastLogits)
        require(lastLogits.all { it.isFinite() })

        val blobs = ArrayList<TensorBlob>(numLayers * 2)
        for (i in 1..(numLayers * 2)) {
            val kvTensor = result[i] as OnnxTensor
            val shape = kvTensor.info.shape.copyOf()
            val buf = kvTensor.floatBuffer
            val arr = FloatArray(buf.remaining())
            buf.get(arr)
            blobs.add(TensorBlob(arr, shape))
        }
        return KvState(lastLogits, blobs)
    }

    private inline fun <T> withStateLock(block: () -> T): T {
        stateLock.lock()
        return try { block() } finally { releaseStateLock() }
    }

    private fun releaseStateLock() {
        // Check after unlock so close() cannot miss the last holder during handoff.
        stateLock.unlock()
        if (closed.get()) tryCloseIdle()
    }

    fun clearSessionCache(sessionId: String? = null): Unit = withStateLock {
        if (sessionId == null) sessionCache.clear() else sessionCache.remove(sessionId)
    }

    /**
     * Non-blocking close safe to call from IME `onDestroy()`.
     * Marks closed immediately so no new inference starts; if [stateLock] is currently held by
     * an in-flight load or inference, that lock holder's `finally` block performs [closeInternal]
     * deterministically on exit without blocking the main thread.
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        isReady = false
        tryCloseIdle()
    }

    private fun tryCloseIdle() {
        if (stateLock.tryLock()) {
            try {
                closeInternal()
            } finally {
                stateLock.unlock()
            }
        }
    }

    private fun closeInternal() {
        isReady = false
        sessionCache.clear()
        try { prefillSession?.close() } catch (_: Throwable) {}
        try { decodeSession?.close() } catch (_: Throwable) {}
        try { statelessSession?.close() } catch (_: Throwable) {}
        prefillSession = null
        decodeSession = null
        statelessSession = null
        kvInputNames = emptyList()
        numLayers = 0
        tokenizer = null
    }

    companion object {
        // A German noun can become an English word when the language changes.
        // Normalize only the model input and only if a split word becomes one whole token.
        private val midSentenceTitle = Regex(""" [A-Z][a-z]+(?= [a-z])""")

        internal fun englishPredictionContext(text: String, tokenizer: ByteLevelBpeTokenizer): String =
            midSentenceTitle.replace(text) { match ->
                val original = match.value
                val lower = original.lowercase(Locale.ROOT)
                if (tokenizer.encode(lower).size == 1 && tokenizer.encode(original).size > 1) lower else original
            }

        internal fun validateModel(dir: File): Boolean =
            OnnxLmReranker(OnnxLmConfig(modelDir = dir)).use { it.load() }


        // Unicode-aware word filter supporting Latin (with diacritics), Cyrillic, Greek, etc.
        internal val CLEAN_WORD_REGEX = Regex("""\p{L}+(?:'\p{L}+)?""")

        private fun findMatchingFile(dir: File, suffix: String): File? {
            if (!dir.isDirectory) return null
            return dir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(suffix) }
        }

        internal fun logProbOf(logits: FloatArray, targetId: Int): Double {
            if (targetId !in logits.indices) return -20.0
            var maxVal = Float.NEGATIVE_INFINITY
            for (v in logits) {
                if (v > maxVal) maxVal = v
            }
            var sumExp = 0.0
            for (v in logits) {
                sumExp += exp((v - maxVal).toDouble())
            }
            val lse = maxVal.toDouble() + ln(sumExp)
            return logits[targetId].toDouble() - lse
        }

        internal fun softmax(logits: FloatArray): FloatArray {
            var maxVal = Float.NEGATIVE_INFINITY
            for (v in logits) if (v > maxVal) maxVal = v
            val out = FloatArray(logits.size)
            var sum = 0.0
            for (i in logits.indices) {
                val e = exp((logits[i] - maxVal).toDouble())
                out[i] = e.toFloat()
                sum += e
            }
            val inv = (1.0 / sum).toFloat()
            for (i in out.indices) out[i] *= inv
            return out
        }

        private fun extractTopWholeWords(
            probs: FloatArray,
            tok: ByteLevelBpeTokenizer,
            topK: Int,
            limit: Int
        ): List<Triple<String, Double, Int>> {
            // Partial top-K selection over vocab (8,192 elements)
            val bestIds = IntArray(topK) { -1 }
            val bestProbs = FloatArray(topK) { -1f }
            var minPos = 0
            for (id in probs.indices) {
                val p = probs[id]
                if (p > bestProbs[minPos]) {
                    bestIds[minPos] = id
                    bestProbs[minPos] = p
                    minPos = 0
                    for (j in 1 until topK) {
                        if (bestProbs[j] < bestProbs[minPos]) minPos = j
                    }
                }
            }
            val pairs = (0 until topK)
                .filter { bestIds[it] >= 0 }
                .map { bestIds[it] to bestProbs[it].toDouble() }
                .sortedByDescending { it.second }

            val out = ArrayList<Triple<String, Double, Int>>(limit)
            val seen = HashSet<String>()
            for ((id, prob) in pairs) {
                val piece = tok.decodeToken(id)
                // Require clean leading-space whole word so we never emit mid-word fragments
                if (!piece.startsWith(" ")) continue
                val w = piece.trim()
                if (w.length < 2 || !CLEAN_WORD_REGEX.matches(w)) continue
                if (seen.add(w)) {
                    out.add(Triple(w, prob, id))
                    if (out.size >= limit) break
                }
            }
            return out
        }
    }
}
