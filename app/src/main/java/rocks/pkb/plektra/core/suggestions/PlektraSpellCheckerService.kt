package rocks.pkb.plektra.core.suggestions

import android.service.textservice.SpellCheckerService
import android.view.textservice.SuggestionsInfo
import android.view.textservice.TextInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Thin Android [SpellCheckerService] adapter delegating all word recognition & compound analysis
 * to Plektra's shared [WordAnalyzer] via [PlektraSpellCheckerCore].
 *
 * Addresses WS-R5 audit requirements:
 * - Non-blocking [Session.onCreate]: dictionary loading runs asynchronously on [Dispatchers.IO]
 *   outside any cache lock so Binder session creation never stalls.
 * - Bounded token length (<= 48 chars) and safe fallback (`RESULT_ATTR_IN_THE_DICTIONARY`) while
 *   loading or when live IME typing preempts background work via [AnalysisPriorityArbiter.SHARED].
 * - Supports refreshing shared user dictionary updates via [refreshUserEntries] so words added
 *   from the IME take effect in existing SpellChecker sessions without restart.
 * - Manifest registration (`AndroidManifest.xml` + `res/xml/spellchecker.xml`) remains a separate
 *   Device-Gate-3 step.
 */
class PlektraSpellCheckerService : SpellCheckerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val userDictionaryStore = UserDictionaryStore()
    private val repositoryCache = ConcurrentHashMap<String, AndroidDictionaryRepository>()

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }

    override fun createSession(): Session = PlektraSpellCheckerSession()

    private fun getOrScheduleRepository(locale: Locale): AndroidDictionaryRepository {
        val key = locale.language.ifBlank { Locale.GERMAN.language }.lowercase(Locale.ROOT)
        val repo = repositoryCache.computeIfAbsent(key) {
            AndroidDictionaryRepository(
                context = applicationContext,
                assets = assets,
                userDictionaryStore = userDictionaryStore,
                baseLocale = locale
            )
        }
        if (!repo.isReady && !repo.isLoadStarted) {
            repo.ensureLoadScheduled {
                serviceScope.launch {
                    repo.loadIfNeeded()
                }
            }
        }
        return repo
    }

    private inner class PlektraSpellCheckerSession : Session() {
        private var sessionLocale: Locale = Locale.getDefault()
        private lateinit var repository: AndroidDictionaryRepository
        private lateinit var core: PlektraSpellCheckerCore
        private lateinit var sessionContext: AnalysisSessionContext

        override fun onCreate() {
            val requested = locale?.takeIf { it.isNotBlank() }
                ?.let { Locale.forLanguageTag(it.replace('_', '-')) }
            sessionLocale = requested ?: Locale.getDefault()
            // Non-blocking: schedules async load on IO worker if not yet ready.
            repository = getOrScheduleRepository(sessionLocale)
            val analyzer = GermanCompoundAnalyzer(
                primaryRepositoryProvider = { repository },
                priorityArbiter = AnalysisPriorityArbiter.SHARED
            )
            core = PlektraSpellCheckerCore(analyzer)
            sessionContext = core.createSessionContext(
                locale = sessionLocale,
                usePersonalization = true
            )
        }

        override fun onGetSuggestions(textInfo: TextInfo?, suggestionsLimit: Int): SuggestionsInfo {
            val text = textInfo?.text?.trim().orEmpty()
            if (text.isEmpty() || text.length > MAX_SPELLCHECK_TOKEN_LENGTH) {
                return SuggestionsInfo(SuggestionsInfo.RESULT_ATTR_IN_THE_DICTIONARY, emptyArray())
            }
            // Never block Binder or mark false errors before dictionary is loaded or while IME is busy.
            if (!repository.isReady || AnalysisPriorityArbiter.SHARED.shouldDeferBackgroundWork()) {
                return SuggestionsInfo(SuggestionsInfo.RESULT_ATTR_IN_THE_DICTIONARY, emptyArray())
            }
            val decision = core.evaluateWord(text, sessionContext, suggestionsLimit.coerceIn(0, 10))
            return core.toAndroidSuggestionsInfo(decision)
        }
    }

    companion object {
        private const val MAX_SPELLCHECK_TOKEN_LENGTH = 48
    }
}
