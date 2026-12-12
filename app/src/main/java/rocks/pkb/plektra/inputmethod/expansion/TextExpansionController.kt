package rocks.pkb.plektra.inputmethod.expansion

import android.content.Context
import android.os.Build
import android.os.Handler
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import java.util.Locale
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.core.InputContextState
import rocks.pkb.plektra.core.Punctuation.NARROW_NO_BREAK_SPACE

class TextExpansionController(
    private val context: Context,
    private val handler: Handler,
    private val inputConnectionProvider: () -> InputConnection?,
    private val inputContextProvider: () -> InputContextState,
    private val isSelectionCollapsedProvider: () -> Boolean = { true },
    private val anchorProvider: () -> View?,
    private val configsProvider: () -> List<ExpansionRuntimeConfig>,
    private val showSuggestionBar: (List<String>, (String) -> Unit) -> Unit,
    private val clearSuggestionBar: () -> Unit,
    private val requestSurfaceUpdate: () -> Unit,
    private val onCommitted: (String) -> Unit,
    /** The clipboard's text for a snippet's {clipboard}; read only when a snippet asks for it. */
    private val clipboardTextProvider: () -> String? = { SnippetPlaceholders.clipboardText(context) },
    /** The locale a snippet's dates are written in; asked only when a snippet has placeholders. */
    private val localeProvider: () -> Locale = { Locale.getDefault() }
) {
    companion object {
        private const val REFRESH_DELAY_MS = 24L
    }

    private val engine = TextExpansionEngine()
    private var refreshRunnable: Runnable? = null
    private var popup: TextExpansionPopup? = null
    private var activeConfig: ExpansionRuntimeConfig? = null
    private var activeQuery: ExpansionQuery? = null
    private var activeMatches: List<ExpansionMatch> = emptyList()
    private var selectedIndex = 0
    private var suggestionBarVisible = false

    private data class FrenchSpacing(val start: Int, val original: String)
    private var frenchSpacing: FrenchSpacing? = null

    /** Route delimiters before punctuation spacing or word correction can change the token. */
    fun handleShortcodeColon(editor: InputConnection, commitColon: () -> Boolean): Boolean {
        val state = inputContextProvider()
        if (!state.isReallyEditable || state.shouldDisableSmartFeatures || !isSelectionCollapsedProvider()) {
            return false
        }
        val config = configsProvider().firstOrNull {
            it.enabled && it.triggerKind == ExpansionTriggerKind.COLON_SHORTCODE
        } ?: return false
        val before = editor.getTextBeforeCursor(TextExpansionEngine.MAX_CONTEXT_CHARS, 0)?.toString()
            ?: return false
        val closing = engine.shortcodeQuery(before)?.closed == false
        if (!closing) frenchSpacing = null
        if (!closing && !engine.canStartShortcode(before)) return false

        // Once attempted, never retry a refused colon through the punctuation pipeline.
        if (!commitColon()) return true
        if (!closing && before.lastOrNull()?.isWhitespace() == true &&
            SettingsManager.shouldApplyFrenchPunctuationSpacing(context)
        ) {
            normalizeFrenchSpacing(editor, before)
        }
        if (closing && config.exactOnClose) {
            // The next key can arrive before a scheduled refresh and hide this token.
            refresh()
        }
        return true
    }

    // "Bonjour :" may still become a shortcode. Keep the typed separator for that case.
    private fun normalizeFrenchSpacing(editor: InputConnection, before: String) {
        val spaces = before.takeLastWhile { it == ' ' || it == '\u00A0' || it == NARROW_NO_BREAK_SPACE }
        if (spaces.isEmpty() || spaces == NARROW_NO_BREAK_SPACE.toString() ||
            before.dropLast(spaces.length).lastOrNull()?.isWhitespace() != false
        ) return
        val token = "$spaces:"
        val start = triggerStart(editor, token) ?: return
        if (replaceAt(editor, start, token, "$NARROW_NO_BREAK_SPACE:")) {
            frenchSpacing = FrenchSpacing(start, spaces)
        }
    }

    fun scheduleRefresh() {
        refreshRunnable?.let(handler::removeCallbacks)
        refreshRunnable = Runnable { refresh() }.also { handler.postDelayed(it, REFRESH_DELAY_MS) }
    }

    fun refresh() {
        refreshMatches()
    }

    /** True if refreshing already handled a closed match that accepts Enter. */
    private fun refreshMatches(): Boolean {
        refreshRunnable?.let(handler::removeCallbacks)
        refreshRunnable = null
        val state = inputContextProvider()
        if (!state.isReallyEditable || state.shouldDisableSmartFeatures || !isSelectionCollapsedProvider()) {
            clear()
            return false
        }
        val configs = configsProvider().filter { it.enabled }
        if (configs.isEmpty()) {
            clear()
            return false
        }
        val inputConnection = inputConnectionProvider() ?: run {
            clear()
            return false
        }
        val text = inputConnection.getTextBeforeCursor(TextExpansionEngine.MAX_CONTEXT_CHARS, 0)?.toString().orEmpty()
        val candidates = configs.mapNotNull { config ->
            val query = when (config.triggerKind) {
                ExpansionTriggerKind.PREFIX -> config.prefix?.let { engine.snippetQuery(text, it) }
                ExpansionTriggerKind.COLON_SHORTCODE -> engine.shortcodeQuery(text)
            } ?: return@mapNotNull null
            config to query
        }
        val latest = candidates.maxByOrNull { (_, query) -> query.tokenStart } ?: run {
            clearUnmatchedQuery(text)
            return false
        }
        val matching = candidates.filter { (_, query) ->
            query.tokenStart == latest.second.tokenStart && query.token == latest.second.token
        }
        val matches = engine.collect(latest.second, matching.map { it.first.source })
        if (matches.isEmpty()) {
            clearUnmatchedQuery(text)
            return false
        }
        val queryChanged = activeQuery?.token != latest.second.token ||
            activeConfig?.source !== latest.first.source
        activeConfig = latest.first
        activeQuery = latest.second
        activeMatches = matches
        if (queryChanged) selectedIndex = 0
        selectedIndex = selectedIndex.coerceAtMost(activeMatches.lastIndex)

        val exact = engine.uniqueExact(latest.second, matches)
        if (latest.second.closed && latest.first.exactOnClose && exact != null) {
            commit(exact, suffix = "")
            return latest.first.activationPolicy.acceptWithEnter
        }
        render(latest.first.presentation)
        return false
    }

    fun handleKeyDown(keyCode: Int): Boolean {
        val enter = keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_DPAD_CENTER
        val selectingWithEnter = enter && hasVisibleMatches() && activeConfig?.activationPolicy?.acceptWithEnter == true
        if (keyCode == KeyEvent.KEYCODE_SPACE ||
            keyCode == KeyEvent.KEYCODE_TAB || enter
        ) {
            // A fast typist can press the activation key before the coalesced refresh runs.
            // Validate the current editor snapshot synchronously rather than missing the match.
            if (refreshMatches() && enter) return true
            // If the editor no longer supplies the visible match, this is still an
            // acceptance key. Do not send the message or pick a different provider.
            if (selectingWithEnter && (!hasVisibleMatches() ||
                    activeConfig?.activationPolicy?.acceptWithEnter != true)
            ) return true
        }
        if (keyCode == KeyEvent.KEYCODE_ESCAPE && hasVisibleMatches()) {
            clear()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP && hasVisibleMatches()) return moveSelection(-1)
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && hasVisibleMatches()) return moveSelection(1)

        val config = activeConfig ?: return false
        val query = activeQuery ?: return false
        val exact = engine.uniqueExact(query, activeMatches)
        return when (keyCode) {
            KeyEvent.KEYCODE_SPACE -> {
                if (config.activationPolicy.exactOnSpace && exact != null) {
                    commit(exact, " ")
                } else if (
                    exact == null &&
                    config.activationPolicy.acceptPrefixWithSpace &&
                    hasVisibleMatches()
                ) {
                    activeMatches.getOrNull(selectedIndex)?.let {
                        commit(it, " ")
                    } ?: false
                } else false
            }
            KeyEvent.KEYCODE_TAB -> acceptIfEnabled(config.activationPolicy.acceptWithTab, exact)
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER ->
                acceptIfEnabled(config.activationPolicy.acceptWithEnter, exact, consumeOnRejection = true)
            else -> false
        }
    }

    private fun clearUnmatchedQuery(text: String) {
        // An empty or mistyped shortcode may still be corrected. The replacement
        // checks the original absolute position and separator again before editing.
        if (frenchSpacing == null) return clear()
        val colon = text.lastIndexOf(':')
        if (colon > 0 && text[colon - 1] == NARROW_NO_BREAK_SPACE &&
            text.substring(colon + 1).none { it.isWhitespace() }
        ) {
            clearMatches()
        } else {
            clear()
        }
    }

    fun clear() {
        frenchSpacing = null
        clearMatches()
    }

    private fun clearMatches() {
        val surfaceChanged = popup != null || suggestionBarVisible
        refreshRunnable?.let(handler::removeCallbacks)
        refreshRunnable = null
        popup?.dismiss()
        popup = null
        activeConfig = null
        activeQuery = null
        activeMatches = emptyList()
        selectedIndex = 0
        if (suggestionBarVisible) {
            suggestionBarVisible = false
            clearSuggestionBar()
        }
        if (surfaceChanged) requestSurfaceUpdate()
    }

    private fun acceptIfEnabled(
        enabled: Boolean,
        exact: ExpansionMatch?,
        consumeOnRejection: Boolean = false
    ): Boolean {
        if (!enabled) return false
        val selected = if (hasVisibleMatches()) activeMatches.getOrNull(selectedIndex) else exact
        selected ?: return false
        // An Enter intended to select a match must never fall through to the app's Send action.
        return commit(selected, "") || consumeOnRejection
    }

    private fun commit(match: ExpansionMatch, suffix: String): Boolean {
        val inputConnection = inputConnectionProvider()
        val query = activeQuery ?: return false
        if (inputConnection == null || !isSelectionCollapsedProvider()) {
            clear()
            return false
        }
        val current = inputConnection.getTextBeforeCursor(TextExpansionEngine.MAX_CONTEXT_CHARS, 0)?.toString().orEmpty()
        if (!current.endsWith(query.token)) {
            clear()
            return false
        }
        val replacement = if (
            match.provider == ExpansionProvider.SNIPPET &&
            SnippetPlaceholders.hasPlaceholders(match.replacement)
        ) {
            SnippetPlaceholders.fill(match.replacement, locale = localeProvider(), clipboard = clipboardTextProvider)
        } else {
            match.replacement
        }
        val output = replacement + suffix
        inputConnection.beginBatchEdit()
        val accepted = try {
            inputConnection.finishComposingText()
            replaceTrigger(inputConnection, query.token, output)
        } finally {
            inputConnection.endBatchEdit()
            clear()
        }
        if (accepted) onCommitted(output)
        return accepted
    }

    private fun replaceTrigger(editor: InputConnection, token: String, output: String): Boolean {
        // Mark the trigger for replacement without deleting it. If the editor refuses
        // edits or cannot identify the cursor, preserve the original text.
        val spacing = frenchSpacing
        if (spacing != null && token.startsWith(':')) {
            val spacedToken = "$NARROW_NO_BREAK_SPACE$token"
            if (triggerStart(editor, spacedToken) == spacing.start) {
                return replaceAt(editor, spacing.start, spacedToken, spacing.original + output)
            }
        }
        val start = triggerStart(editor, token) ?: return false
        return replaceAt(editor, start, token, output)
    }

    private fun replaceAt(editor: InputConnection, start: Int, token: String, output: String): Boolean {
        if (!editor.setComposingRegion(start, start + token.length)) return false
        return try {
            editor.commitText(output, 1)
        } finally {
            editor.finishComposingText()
        }
    }

    private fun triggerStart(editor: InputConnection, token: String): Int? {
        fun locate(text: CharSequence, offset: Int, start: Int, end: Int): Int? {
            val from = end - token.length
            if (start != end || offset < 0 || from < 0 || end > text.length ||
                text.subSequence(from, end).toString() != token
            ) return null
            return offset + from
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val window = editor.getSurroundingText(token.length, 0, 0)
            if (window != null && window.offset >= 0) {
                return locate(window.text, window.offset, window.selectionStart, window.selectionEnd)
            }
        }
        val snapshot = editor.getExtractedText(ExtractedTextRequest().apply {
            hintMaxChars = TextExpansionEngine.MAX_CONTEXT_CHARS
            hintMaxLines = 1
        }, 0) ?: return null
        return locate(snapshot.text ?: return null, snapshot.startOffset, snapshot.selectionStart, snapshot.selectionEnd)
    }

    private fun render(presentation: ExpansionPresentation) {
        when (presentation) {
            ExpansionPresentation.OFF -> {
                val surfaceChanged = popup != null || suggestionBarVisible
                popup?.dismiss()
                popup = null
                if (suggestionBarVisible) {
                    suggestionBarVisible = false
                    clearSuggestionBar()
                }
                if (surfaceChanged) requestSurfaceUpdate()
            }
            ExpansionPresentation.FLOATING_POPUP -> {
                if (suggestionBarVisible) {
                    suggestionBarVisible = false
                    clearSuggestionBar()
                    requestSurfaceUpdate()
                }
                val anchor = anchorProvider() ?: return
                val currentPopup = popup ?: TextExpansionPopup(
                    context = context,
                    onSelected = { commit(it, "") },
                    onDismissed = {
                        popup = null
                        activeConfig = null
                        activeQuery = null
                        activeMatches = emptyList()
                        selectedIndex = 0
                    }
                ).also { popup = it }
                if (currentPopup.isShowing()) currentPopup.update(anchor, activeMatches)
                else currentPopup.show(anchor, activeMatches)
            }
            ExpansionPresentation.SUGGESTION_BAR -> {
                popup?.dismiss()
                popup = null
                val labels = activeMatches.take(3).map { it.displayText }
                showSuggestionBar(labels) { label ->
                    activeMatches.firstOrNull { it.displayText == label }?.let { commit(it, "") }
                }
                suggestionBarVisible = true
                requestSurfaceUpdate()
            }
        }
    }

    private fun hasVisibleMatches(): Boolean =
        activeMatches.isNotEmpty() && (suggestionBarVisible || popup?.isShowing() == true)

    private fun moveSelection(delta: Int): Boolean {
        if (activeMatches.isEmpty()) return false
        val lastVisibleIndex = when (activeConfig?.presentation) {
            ExpansionPresentation.SUGGESTION_BAR -> minOf(2, activeMatches.lastIndex)
            else -> activeMatches.lastIndex
        }
        selectedIndex = (selectedIndex + delta).coerceIn(0, lastVisibleIndex)
        popup?.moveSelection(delta)
        return true
    }
}
