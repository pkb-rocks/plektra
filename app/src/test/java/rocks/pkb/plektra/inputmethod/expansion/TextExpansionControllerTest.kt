package rocks.pkb.plektra.inputmethod.expansion

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.PersistableBundle
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.widget.EditText
import rocks.pkb.plektra.data.emoji.EmojiAvailability
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.core.AutoCorrectionManager
import rocks.pkb.plektra.core.DeferredPunctuationSpaceTracker
import rocks.pkb.plektra.core.InputContextState
import rocks.pkb.plektra.core.ModifierStateController
import rocks.pkb.plektra.core.NavModeController
import rocks.pkb.plektra.core.TextInputController
import rocks.pkb.plektra.inputmethod.AlternateCharacterManager
import rocks.pkb.plektra.inputmethod.InputEventRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.Locale
import org.robolectric.annotation.Config
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TextExpansionControllerTest {
    private val editableState = InputContextState(
        isEditable = true,
        isReallyEditable = true,
        inputClass = InputType.TYPE_CLASS_TEXT,
        inputVariation = InputType.TYPE_TEXT_VARIATION_NORMAL,
        inputType = InputType.TYPE_CLASS_TEXT,
        restrictedReason = null
    )

    private fun acceptingEditor(): InputConnection = mock(InputConnection::class.java).apply {
        `when`(getExtractedText(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(0)))
            .thenAnswer {
                val current = checkNotNull(getTextBeforeCursor(TextExpansionEngine.MAX_CONTEXT_CHARS, 0))
                ExtractedText().apply {
                    startOffset = 12
                    text = current
                    selectionStart = current.length
                    selectionEnd = current.length
                }
            }
        `when`(setComposingRegion(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt()))
            .thenReturn(true)
        `when`(commitText(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq(1)))
            .thenReturn(true)
    }

    @Test
    @Config(sdk = [29, 33])
    fun rapidShortcodesCloseBeforeTheNextKeyOnTouchHardwareAndAltWithFrenchSpacing() {
        val app = RuntimeEnvironment.getApplication()
        SettingsManager.setFrenchPunctuationSpacing(app, true)
        SettingsManager.setFrenchPunctuationOnlyFrenchLayouts(app, false)
        val source = EmojiShortcodeSource(app.assets, EmojiAvailability.bundledFont { true })
        val config = config(source, enabled = true).copy(
            presentation = ExpansionPresentation.OFF, exactOnClose = true
        )
        SettingsManager.setSpaceAfterPunctuation(app, ":")
        for (path in listOf("touch", "hardware", "alt")) {
            DeferredPunctuationSpaceTracker.startField(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT })
            val editor = checkNotNull(EditText(app).onCreateInputConnection(EditorInfo()))
            val commits = mutableListOf<String>()
            val controller = TextExpansionController(
                context = app, handler = Handler(Looper.getMainLooper()),
                inputConnectionProvider = { editor }, inputContextProvider = { editableState },
                anchorProvider = { null }, configsProvider = { listOf(config) },
                showSuggestionBar = { _, _ -> }, clearSuggestionBar = {},
                requestSurfaceUpdate = {}, onCommitted = { commits.add(it) }
            )
            val modifiers = ModifierStateController(300L)
            val router = InputEventRouter(app, NavModeController(app, modifiers))
            router.textExpansionController = controller
            val correction = AutoCorrectionManager(app)
            val input = TextInputController(app, modifiers, 300L)
            val alternate = AlternateCharacterManager(app.assets, SettingsManager.getPreferences(app), app)
            alternate.onBoundaryTextRequested = { text, connection ->
                DeferredPunctuationSpaceTracker.prepareForTextCommit(app, connection, text)
                router.handleBoundaryText(app, text, connection, true, false, correction, {})
            }
            alternate.onAltCharInserted = router::onAltCharCommitted
            fun type(text: String) {
                for (char in text) {
                    val viaAlt = path == "alt" && char == ':'
                    if (!viaAlt) DeferredPunctuationSpaceTracker.prepareForTextCommit(app, editor, char.toString())
                    val handled = if (viaAlt) {
                        alternate.handleAltCombination(
                            KeyEvent.KEYCODE_A, editor, null, mapOf(KeyEvent.KEYCODE_A to ":")
                        ) { _, _ -> false }
                    } else if (path == "hardware" && char == ':') {
                        router.handleTextInputPipeline(
                            context = app, keyCode = KeyEvent.KEYCODE_SEMICOLON, event = null,
                            inputConnection = editor, shouldDisableSuggestions = true,
                            shouldDisableAutoCorrect = true, shouldDisableAutoCapitalize = true,
                            shouldDisableDoubleSpaceToPeriod = true, isAutoCorrectEnabled = false,
                            textInputController = input, autoCorrectionManager = correction,
                            inputContextState = editableState, enableShiftOneShot = null,
                            typedText = ":", updateStatusBar = {}
                        )
                    } else {
                        router.handleBoundaryText(
                            app, char.toString(), editor, true, false, correction, {}
                        )
                    }
                    if (!handled) editor.commitText(char.toString(), 1)
                    controller.scheduleRefresh()
                }
            }
            type("Hi :grinning_face:")
            assertEquals(listOf("😀"), commits)
            type(":tada:")
            assertEquals(listOf("😀", "🎉"), commits)
            type(" Bonjour:")
            assertTrue(path, DeferredPunctuationSpaceTracker.spaceComesBefore("s"))
            type("salut! Bonjour :")
            assertEquals("Hi 😀🎉 Bonjour\u202F: salut\u202F! Bonjour\u202F:", editor.getTextBeforeCursor(100, 0).toString())
            // The opening delimiter can outlive a refresh before it becomes a shortcode.
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(30))
            type("tada::tada:")
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(30))
            assertEquals(path, "Hi 😀🎉 Bonjour\u202F: salut\u202F! Bonjour 🎉🎉", editor.getTextBeforeCursor(100, 0).toString())
        }
    }

    @Test
    @Config(sdk = [29, 33])
    fun correctingAnUnmatchedShortcodeRestoresTheTypedFrenchSeparator() {
        val app = RuntimeEnvironment.getApplication()
        SettingsManager.setFrenchPunctuationSpacing(app, true)
        SettingsManager.setFrenchPunctuationOnlyFrenchLayouts(app, false)
        val source = EmojiShortcodeSource(app.assets, EmojiAvailability.bundledFont { true })
        val config = config(source, enabled = true).copy(
            presentation = ExpansionPresentation.SUGGESTION_BAR, exactOnClose = true
        )
        for (typo in listOf("x", "-")) {
            val editor = checkNotNull(EditText(app).onCreateInputConnection(EditorInfo()))
            var visible = false
            val controller = TextExpansionController(
                context = app, handler = Handler(Looper.getMainLooper()),
                inputConnectionProvider = { editor }, inputContextProvider = { editableState },
                anchorProvider = { null }, configsProvider = { listOf(config) },
                showSuggestionBar = { _, _ -> visible = true }, clearSuggestionBar = { visible = false },
                requestSurfaceUpdate = {}, onCommitted = {}
            )
            fun colon() = assertTrue(controller.handleShortcodeColon(editor) { editor.commitText(":", 1) })
            editor.commitText("Bonjour ", 1)
            colon()
            editor.commitText("tada", 1)
            controller.refresh()
            assertTrue(visible)
            editor.commitText(typo, 1)
            controller.scheduleRefresh()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(30))
            assertFalse(visible)
            assertEquals("Bonjour\u202F:tada$typo", editor.getTextBeforeCursor(100, 0).toString())
            editor.deleteSurroundingText(1, 0)
            colon()
            assertEquals("Bonjour 🎉", editor.getTextBeforeCursor(100, 0).toString())
        }
    }

    @Test
    fun automaticCloseWithoutAnAbsoluteCursorKeepsTheEntireShortcode() {
        val app = RuntimeEnvironment.getApplication()
        val editor = object : BaseInputConnection(View(app), true) {
            override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int) = null
            override fun getExtractedText(request: ExtractedTextRequest?, flags: Int) = null
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
                error("Must preserve the trigger")
        }
        val source = EmojiShortcodeSource(app.assets, EmojiAvailability.bundledFont { true })
        val config = config(source, enabled = true).copy(exactOnClose = true)
        val controller = TextExpansionController(
            context = app, handler = Handler(Looper.getMainLooper()),
            inputConnectionProvider = { editor }, inputContextProvider = { editableState },
            anchorProvider = { null }, configsProvider = { listOf(config) },
            showSuggestionBar = { _, _ -> }, clearSuggestionBar = {},
            requestSurfaceUpdate = {}, onCommitted = { error("No absolute cursor") }
        )
        editor.commitText("Hi :grinning_face", 1)
        controller.scheduleRefresh()
        assertTrue(controller.handleShortcodeColon(editor) { editor.commitText(":", 1) })
        assertEquals("Hi :grinning_face:", editor.getTextBeforeCursor(100, 0).toString())
    }

    @Test
    fun rejectedReplacementLeavesTheTriggerAndNeverClaimsACommit() {
        for (snapshotAvailable in listOf(true, false)) {
            val app = RuntimeEnvironment.getApplication()
            val editor = object : BaseInputConnection(View(app), true) {
                var batchDepth = 0
                var deleted = false
                var rejected = false
                override fun beginBatchEdit(): Boolean { batchDepth++; return true }
                override fun endBatchEdit(): Boolean { batchDepth--; return true }
                override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int) = null
                override fun getExtractedText(request: ExtractedTextRequest?, flags: Int) =
                    if (!snapshotAvailable) null else ExtractedText().apply {
                        text = "Hi 😀:wave"
                        selectionStart = text.length
                        selectionEnd = text.length
                    }
                override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                    deleted = true
                    return super.deleteSurroundingText(beforeLength, afterLength)
                }
                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    if (text.toString() == "Hi 😀:wave") return super.commitText(text, newCursorPosition)
                    rejected = true
                    return false
                }
            }
            val source = EmojiShortcodeSource(app.assets, EmojiAvailability.bundledFont { true })
            val config = config(source, enabled = true).copy(presentation = ExpansionPresentation.SUGGESTION_BAR)
            var tap: (() -> Unit)? = null
            val controller = TextExpansionController(
                context = app, handler = Handler(Looper.getMainLooper()),
                inputConnectionProvider = { editor }, inputContextProvider = { editableState },
                anchorProvider = { null }, configsProvider = { listOf(config) },
                showSuggestionBar = { labels, accept -> tap = { accept(labels.first()) } },
                clearSuggestionBar = { tap = null }, requestSurfaceUpdate = {},
                onCommitted = { error("Editor rejected replacement") }
            )
            editor.commitText("Hi 😀:wave", 1)
            controller.scheduleRefresh()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(30))
            checkNotNull(tap).invoke()
            assertEquals("Hi 😀:wave", editor.getTextBeforeCursor(100, 0).toString())
            assertEquals(0, editor.batchDepth)
            assertEquals(snapshotAvailable, editor.rejected)
            assertFalse(editor.deleted)
            assertEquals(null, tap)
        }
    }

    @Test
    fun refusedComposingRegionKeepsTheOriginalAndPreventsADuplicateInsertion() {
        val editor = acceptingEditor()
        `when`(editor.getTextBeforeCursor(TextExpansionEngine.MAX_CONTEXT_CHARS, 0)).thenReturn("!sig")
        `when`(editor.setComposingRegion(12, 16)).thenReturn(false)
        val controller = prefixController(editor, SnippetExpansionSource { mapOf("sig" to "Regards") },
            clipboard = { "" }, onCommitted = { error("Must not report success") })
        assertFalse(controller.handleKeyDown(KeyEvent.KEYCODE_SPACE))
        verify(editor, org.mockito.Mockito.never()).commitText("Regards ", 1)
        verify(editor).endBatchEdit()
    }

    @Test
    fun enterBeforeDelayedRefreshConsumesAClosedMatchEvenWhenTheEditorRejectsIt() {
        val app = RuntimeEnvironment.getApplication()
        val editor = acceptingEditor()
        val token = ":grinning_face:"
        `when`(editor.getTextBeforeCursor(TextExpansionEngine.MAX_CONTEXT_CHARS, 0)).thenReturn(token)
        `when`(editor.setComposingRegion(12, 12 + token.length)).thenReturn(false)
        val source = EmojiShortcodeSource(app.assets, EmojiAvailability.bundledFont { true })
        val config = config(source, enabled = true).copy(
            presentation = ExpansionPresentation.SUGGESTION_BAR, exactOnClose = true,
            activationPolicy = ExpansionActivationPolicy(false, false, false, true)
        )
        val controller = TextExpansionController(
            context = app, handler = Handler(Looper.getMainLooper()),
            inputConnectionProvider = { editor }, inputContextProvider = { editableState },
            anchorProvider = { null }, configsProvider = { listOf(config) },
            showSuggestionBar = { _, _ -> }, clearSuggestionBar = {},
            requestSurfaceUpdate = {}, onCommitted = { error("Editor refused the region") }
        )
        controller.scheduleRefresh()
        assertTrue(controller.handleKeyDown(KeyEvent.KEYCODE_ENTER))
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(30))
        verify(editor).setComposingRegion(12, 12 + token.length)
        verify(editor, org.mockito.Mockito.never()).deleteSurroundingText(token.length, 0)
    }

    @Test
    fun enterOnVisibleShortcodeDoesNotFallThroughToSendAfterEditorContextLoss() {
        val app = RuntimeEnvironment.getApplication()
        val editor = acceptingEditor()
        `when`(editor.getTextBeforeCursor(TextExpansionEngine.MAX_CONTEXT_CHARS, 0))
            .thenReturn(":wave", null)
        val source = EmojiShortcodeSource(app.assets, EmojiAvailability.bundledFont { true })
        val config = config(source, enabled = true).copy(
            presentation = ExpansionPresentation.SUGGESTION_BAR,
            activationPolicy = ExpansionActivationPolicy(false, false, false, true)
        )
        var visible = false
        val controller = TextExpansionController(
            context = app, handler = Handler(Looper.getMainLooper()),
            inputConnectionProvider = { editor }, inputContextProvider = { editableState },
            anchorProvider = { null }, configsProvider = { listOf(config) },
            showSuggestionBar = { _, _ -> visible = true }, clearSuggestionBar = { visible = false },
            requestSurfaceUpdate = {}, onCommitted = { error("Editor lost context") }
        )
        controller.refresh()
        assertTrue(visible)
        assertTrue(controller.handleKeyDown(KeyEvent.KEYCODE_ENTER))
        assertFalse(visible)
        assertFalse(controller.handleKeyDown(KeyEvent.KEYCODE_ENTER))
        verify(editor, org.mockito.Mockito.never()).deleteSurroundingText(5, 0)
    }

    @Test
    @Config(sdk = [29, 33, 34])
    fun tappingConsecutiveEmojiShortcodesPreservesTheFirstSelectionWithoutSpaces() {
        val app = RuntimeEnvironment.getApplication()
        val field = EditText(app)
        val editor = checkNotNull(field.onCreateInputConnection(EditorInfo()))
        val source = EmojiShortcodeSource(app.assets, EmojiAvailability.bundledFont { true })
        val config = config(source, enabled = true).copy(presentation = ExpansionPresentation.SUGGESTION_BAR)
        var tapFirst: (() -> Unit)? = null
        val controller = TextExpansionController(
            context = app, handler = Handler(Looper.getMainLooper()),
            inputConnectionProvider = { editor }, inputContextProvider = { editableState },
            anchorProvider = { null }, configsProvider = { listOf(config) },
            showSuggestionBar = { labels, accept -> tapFirst = { accept(labels.first()) } },
            clearSuggestionBar = { tapFirst = null }, requestSurfaceUpdate = {}, onCommitted = {}
        )
        editor.commitText("Hi ", 1)
        for (code in listOf(":smile", ":wave", ":smile:")) {
            for (char in code) {
                editor.commitText(char.toString(), 1)
                controller.scheduleRefresh()
            }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(30))
            checkNotNull(tapFirst) { "No selectable match for $code" }.invoke()
            assertEquals(null, tapFirst)
        }
        assertEquals("Hi 😀👋😀", editor.getTextBeforeCursor(100, 0).toString())
    }

    @Test
    fun onlyShortcodesGainAnEmojiBoundaryAndNeverReplaceThePrecedingCluster() {
        val engine = TextExpansionEngine()
        for (emoji in listOf("😀", "❤️", "👋🏽", "👨‍👩‍👧‍👦", "🇩🇪", "1️⃣", "🏴\uDB40\uDC67\uDB40\uDC62\uDB40\uDC7F")) {
            val text = "Hi $emoji"
            val query = checkNotNull(engine.shortcodeQuery("$text:smile:")) { emoji }
            assertEquals(text.length, query.tokenStart)
            assertEquals(":smile:", query.token)
            assertEquals(null, engine.snippetQuery("$text!sig", '!'))
        }
        for (prefix in listOf("11", "foo", "ä", "#", "*", "12\uFE0F", "x\u20E3", "https://site/", "字")) {
            assertEquals(prefix, null, engine.shortcodeQuery("$prefix:smile"))
        }
    }

    @Test
    fun clearingSuggestionBarCanReenterFromImeFinishWithoutRecursion() {
        val connection = mock(InputConnection::class.java)
        `when`(connection.getTextBeforeCursor(TextExpansionEngine.MAX_CONTEXT_CHARS, 0)).thenReturn("!id")
        var clears = 0
        lateinit var expansion: TextExpansionController
        expansion = TextExpansionController(
            context = RuntimeEnvironment.getApplication(), handler = Handler(Looper.getMainLooper()),
            inputConnectionProvider = { connection }, inputContextProvider = { editableState },
            anchorProvider = { null }, configsProvider = {
                listOf(ExpansionRuntimeConfig(
                    source = SnippetExpansionSource { mapOf("id" to "value") },
                    triggerKind = ExpansionTriggerKind.PREFIX, prefix = '!', enabled = true,
                    presentation = ExpansionPresentation.SUGGESTION_BAR,
                    activationPolicy = ExpansionActivationPolicy(false, false, true, false)
                ))
            }, showSuggestionBar = { _, _ -> }, clearSuggestionBar = {
                clears++
                check(clears == 1) { "IME teardown must not clear the same bar recursively" }
                expansion.clear()
            }, requestSurfaceUpdate = {}, onCommitted = {}
        )
        expansion.refresh()
        expansion.clear()
        expansion.clear()
        assertEquals(1, clears)
    }

    @Test
    fun disabledProvidersDoNotLoadAssetsOrQueryTheEditor() {
        val source = EmojiShortcodeSource(RuntimeEnvironment.getApplication().assets)
        var editorQueries = 0
        val controller = controller(
            state = editableState,
            configs = listOf(config(source, enabled = false)),
            onEditorQuery = { editorQueries++ }
        )

        controller.refresh()

        assertEquals(0, editorQueries)
        assertEquals(false, source.isLoadedForTests())
    }

    @Test
    fun restrictedFieldsDoNotQueryTheEditor() {
        var editorQueries = 0
        val restricted = editableState.copy(restrictedReason = InputContextState.RestrictedReason.EMAIL)
        val controller = controller(
            state = restricted,
            configs = listOf(config(SnippetExpansionSource { mapOf("id" to "value") }, enabled = true)),
            onEditorQuery = { editorQueries++ }
        )

        controller.refresh()

        assertEquals(0, editorQueries)
    }

    @Test
    fun literalEditorDoesNotQueryOrExpandItsOwnSnippetDefinition() {
        var editorQueries = 0
        val info = android.view.inputmethod.EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            privateImeOptions = InputContextState.LITERAL_ENTRY_IME_OPTION
        }
        val controller = controller(
            state = InputContextState.fromEditorInfo(info),
            configs = listOf(config(SnippetExpansionSource { mapOf("id" to "value") }, enabled = true)),
            onEditorQuery = { editorQueries++ }
        )
        controller.refresh()
        assertEquals(false, controller.handleKeyDown(KeyEvent.KEYCODE_SPACE))
        assertEquals(false, controller.handleKeyDown(KeyEvent.KEYCODE_TAB))
        assertEquals(0, editorQueries)
    }

    @Test
    fun rawModeAppsDoNotQueryOrExpandText() {
        var editorQueries = 0
        val controller = controller(
            state = editableState.copy(isAppRawMode = true),
            configs = listOf(config(SnippetExpansionSource { mapOf("id" to "value") }, enabled = true)),
            onEditorQuery = { editorQueries++ }
        )

        controller.refresh()

        assertEquals(0, editorQueries)
    }

    @Test
    fun activeSelectionDoesNotQueryOrReplaceEditorText() {
        var editorQueries = 0
        val controller = TextExpansionController(
            context = RuntimeEnvironment.getApplication(),
            handler = Handler(Looper.getMainLooper()),
            inputConnectionProvider = {
                editorQueries++
                null
            },
            inputContextProvider = { editableState },
            isSelectionCollapsedProvider = { false },
            anchorProvider = { null },
            configsProvider = {
                listOf(config(SnippetExpansionSource { mapOf("id" to "value") }, enabled = true))
            },
            showSuggestionBar = { _, _ -> },
            clearSuggestionBar = {},
            requestSurfaceUpdate = {},
            onCommitted = {}
        )

        controller.refresh()

        assertEquals(0, editorQueries)
    }

    @Test
    fun activationKeyRefreshesImmediatelyBeforeAQueuedRefreshCanRun() {
        val inputConnection = acceptingEditor()
        `when`(inputConnection.getTextBeforeCursor(TextExpansionEngine.MAX_CONTEXT_CHARS, 0))
            .thenReturn("!sig")
        val source = SnippetExpansionSource { mapOf("sig" to "Regards") }
        val controller = TextExpansionController(
            context = RuntimeEnvironment.getApplication(),
            handler = Handler(Looper.getMainLooper()),
            inputConnectionProvider = { inputConnection },
            inputContextProvider = { editableState },
            anchorProvider = { null },
            configsProvider = {
                listOf(
                    ExpansionRuntimeConfig(
                        source = source,
                        triggerKind = ExpansionTriggerKind.PREFIX,
                        enabled = true,
                        prefix = '!',
                        presentation = ExpansionPresentation.OFF,
                        activationPolicy = ExpansionActivationPolicy(
                            exactOnSpace = true,
                            acceptPrefixWithSpace = false,
                            acceptWithTab = true,
                            acceptWithEnter = false
                        )
                    )
                )
            },
            showSuggestionBar = { _, _ -> },
            clearSuggestionBar = {},
            requestSurfaceUpdate = {},
            onCommitted = {}
        )
        controller.scheduleRefresh()

        assertTrue(controller.handleKeyDown(KeyEvent.KEYCODE_SPACE))
        verify(inputConnection).setComposingRegion(12, 16)
        verify(inputConnection, org.mockito.Mockito.never()).deleteSurroundingText(4, 0)
        verify(inputConnection).commitText("Regards ", 1)
    }

    @Test
    fun prefixSpaceOptionAcceptsHighlightedNonExactMatchAndKeepsSpace() {
        val inputConnection = acceptingEditor()
        `when`(inputConnection.getTextBeforeCursor(TextExpansionEngine.MAX_CONTEXT_CHARS, 0))
            .thenReturn("!si")
        val controller = TextExpansionController(
            context = RuntimeEnvironment.getApplication(),
            handler = Handler(Looper.getMainLooper()),
            inputConnectionProvider = { inputConnection },
            inputContextProvider = { editableState },
            anchorProvider = { null },
            configsProvider = {
                listOf(
                    ExpansionRuntimeConfig(
                        source = SnippetExpansionSource { mapOf("sig" to "Regards") },
                        triggerKind = ExpansionTriggerKind.PREFIX,
                        enabled = true,
                        prefix = '!',
                        presentation = ExpansionPresentation.SUGGESTION_BAR,
                        activationPolicy = ExpansionActivationPolicy(
                            exactOnSpace = false,
                            acceptPrefixWithSpace = true,
                            acceptWithTab = true,
                            acceptWithEnter = false
                        )
                    )
                )
            },
            showSuggestionBar = { _, _ -> },
            clearSuggestionBar = {},
            requestSurfaceUpdate = {},
            onCommitted = {}
        )

        assertTrue(controller.handleKeyDown(KeyEvent.KEYCODE_SPACE))
        verify(inputConnection).setComposingRegion(12, 15)
        verify(inputConnection, org.mockito.Mockito.never()).deleteSurroundingText(3, 0)
        verify(inputConnection).commitText("Regards ", 1)
    }

    @Test
    fun snippetPlaceholdersAreFilledAsTheSnippetExpands() {
        val inputConnection = acceptingEditor()
        `when`(inputConnection.getTextBeforeCursor(TextExpansionEngine.MAX_CONTEXT_CHARS, 0))
            .thenReturn("!link")
        var committed: String? = null
        val controller = prefixController(
            inputConnection,
            SnippetExpansionSource { mapOf("link" to "See {clipboard} ({name})") },
            clipboard = { "https://example.org" },
            onCommitted = { committed = it }
        )

        assertTrue(controller.handleKeyDown(KeyEvent.KEYCODE_SPACE))
        verify(inputConnection).commitText("See https://example.org ({name}) ", 1)
        assertEquals("See https://example.org ({name}) ", committed)
    }

    @Test
    fun snippetsWithoutPlaceholdersNeverReadTheClipboard() {
        val inputConnection = acceptingEditor()
        `when`(inputConnection.getTextBeforeCursor(TextExpansionEngine.MAX_CONTEXT_CHARS, 0))
            .thenReturn("!sig")
        var reads = 0
        val controller = prefixController(
            inputConnection,
            SnippetExpansionSource { mapOf("sig" to "Regards") },
            clipboard = { reads++; "unused" }
        )

        assertTrue(controller.handleKeyDown(KeyEvent.KEYCODE_SPACE))
        verify(inputConnection).commitText("Regards ", 1)
        assertEquals(0, reads)
    }

    @Test
    fun onlySnippetsFillPlaceholders() {
        val inputConnection = acceptingEditor()
        `when`(inputConnection.getTextBeforeCursor(TextExpansionEngine.MAX_CONTEXT_CHARS, 0))
            .thenReturn("!sig")
        val symbols = object : ExpansionSource {
            override val provider = ExpansionProvider.SYMBOL
            override fun matches(query: ExpansionQuery, limit: Int) =
                listOf(ExpansionMatch(provider, "sig", "{clipboard}", query.token, query.tokenStart))
        }
        val controller = prefixController(inputConnection, symbols, clipboard = { "clip" })

        assertTrue(controller.handleKeyDown(KeyEvent.KEYCODE_SPACE))
        verify(inputConnection).commitText("{clipboard} ", 1)
    }

    @Test
    fun snippetDatesAreWrittenInTheProvidedLocaleAskedOnlyForPlaceholders() {
        val inputConnection = acceptingEditor()
        `when`(inputConnection.getTextBeforeCursor(TextExpansionEngine.MAX_CONTEXT_CHARS, 0)).thenReturn("!d")
        var asked = 0
        var committed: String? = null
        val controller = TextExpansionController(
            context = RuntimeEnvironment.getApplication(),
            handler = Handler(Looper.getMainLooper()),
            inputConnectionProvider = { inputConnection },
            inputContextProvider = { editableState },
            anchorProvider = { null },
            configsProvider = { listOf(prefixConfig(SnippetExpansionSource { mapOf("d" to "{day}", "s" to "Regards") })) },
            showSuggestionBar = { _, _ -> },
            clearSuggestionBar = {},
            requestSurfaceUpdate = {},
            onCommitted = { committed = it },
            localeProvider = { asked++; Locale.GERMANY }
        )
        assertTrue(controller.handleKeyDown(KeyEvent.KEYCODE_SPACE))
        val today = java.text.SimpleDateFormat("EEEE", Locale.GERMANY).format(java.util.Date())
        assertEquals("$today ", committed)
        assertEquals(1, asked)

        `when`(inputConnection.getTextBeforeCursor(TextExpansionEngine.MAX_CONTEXT_CHARS, 0)).thenReturn("!s")
        assertTrue(controller.handleKeyDown(KeyEvent.KEYCODE_SPACE))
        assertEquals("Regards ", committed)
        assertEquals("a snippet without placeholders asks for no locale", 1, asked)
    }

    @Test
    fun snippetClipboardIsTheCopiedText() {
        assertEquals("[copied] ", expandWithSystemClipboard(ClipData.newPlainText("text", "copied")))
    }

    @Test
    fun snippetClipboardLeavesOutCopiesMarkedSensitive() {
        val clip = ClipData.newPlainText("password", "hunter2").apply {
            description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        }
        assertEquals("[] ", expandWithSystemClipboard(clip))
    }

    @Test
    fun snippetClipboardNeverResolvesACopiedFile() {
        // Resolving a content URI would read another app's provider on the typing path
        RecordingProvider.opened = false
        Robolectric.buildContentProvider(RecordingProvider::class.java).create(RecordingProvider.AUTHORITY)
        val copiedFile = Uri.parse("content://${RecordingProvider.AUTHORITY}/notes/1")
        assertEquals("[] ", expandWithSystemClipboard(ClipData.newRawUri("file", copiedFile)))
        assertFalse("the copied file was opened", RecordingProvider.opened)
    }

    class RecordingProvider : ContentProvider() {
        companion object {
            const val AUTHORITY = "rocks.pkb.plektra.test.copied"
            @Volatile var opened = false
        }

        override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?): AssetFileDescriptor? {
            opened = true
            return null
        }

        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun getType(uri: Uri): String = "text/plain"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }

    @Test
    fun snippetClipboardStaysEmptyWhileTheDeviceIsLocked() {
        val keyguard = RuntimeEnvironment.getApplication().getSystemService(KeyguardManager::class.java)
        shadowOf(keyguard).setIsDeviceLocked(true)
        assertEquals("[] ", expandWithSystemClipboard(ClipData.newPlainText("text", "copied")))
    }

    /** "!clip" expanded to "[{clipboard}]" with [clip] on the system clipboard, as the keyboard reads it. */
    private fun expandWithSystemClipboard(clip: ClipData): String? {
        val app = RuntimeEnvironment.getApplication()
        (app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
        val inputConnection = acceptingEditor()
        `when`(inputConnection.getTextBeforeCursor(TextExpansionEngine.MAX_CONTEXT_CHARS, 0)).thenReturn("!clip")
        var committed: String? = null
        val controller = TextExpansionController(
            context = app,
            handler = Handler(Looper.getMainLooper()),
            inputConnectionProvider = { inputConnection },
            inputContextProvider = { editableState },
            anchorProvider = { null },
            configsProvider = { listOf(prefixConfig(SnippetExpansionSource { mapOf("clip" to "[{clipboard}]") })) },
            showSuggestionBar = { _, _ -> },
            clearSuggestionBar = {},
            requestSurfaceUpdate = {},
            onCommitted = { committed = it }
        )
        assertTrue(controller.handleKeyDown(KeyEvent.KEYCODE_SPACE))
        return committed
    }

    private fun prefixConfig(source: ExpansionSource) = ExpansionRuntimeConfig(
        source = source,
        triggerKind = ExpansionTriggerKind.PREFIX,
        enabled = true,
        prefix = '!',
        presentation = ExpansionPresentation.OFF,
        activationPolicy = ExpansionActivationPolicy(
            exactOnSpace = true,
            acceptPrefixWithSpace = false,
            acceptWithTab = true,
            acceptWithEnter = false
        )
    )

    private fun prefixController(
        inputConnection: InputConnection,
        source: ExpansionSource,
        clipboard: () -> String?,
        onCommitted: (String) -> Unit = {}
    ) = TextExpansionController(
        context = RuntimeEnvironment.getApplication(),
        handler = Handler(Looper.getMainLooper()),
        inputConnectionProvider = { inputConnection },
        inputContextProvider = { editableState },
        anchorProvider = { null },
        configsProvider = {
            listOf(
                ExpansionRuntimeConfig(
                    source = source,
                    triggerKind = ExpansionTriggerKind.PREFIX,
                    enabled = true,
                    prefix = '!',
                    presentation = ExpansionPresentation.OFF,
                    activationPolicy = ExpansionActivationPolicy(
                        exactOnSpace = true,
                        acceptPrefixWithSpace = false,
                        acceptWithTab = true,
                        acceptWithEnter = false
                    )
                )
            )
        },
        showSuggestionBar = { _, _ -> },
        clearSuggestionBar = {},
        requestSurfaceUpdate = {},
        onCommitted = onCommitted,
        clipboardTextProvider = clipboard
    )

    private fun config(source: ExpansionSource, enabled: Boolean) = ExpansionRuntimeConfig(
        source = source,
        triggerKind = ExpansionTriggerKind.COLON_SHORTCODE,
        enabled = enabled,
        presentation = ExpansionPresentation.FLOATING_POPUP,
        activationPolicy = ExpansionActivationPolicy(
            exactOnSpace = false,
            acceptPrefixWithSpace = false,
            acceptWithTab = true,
            acceptWithEnter = false
        )
    )

    private fun controller(
        state: InputContextState,
        configs: List<ExpansionRuntimeConfig>,
        onEditorQuery: () -> Unit
    ) = TextExpansionController(
        context = RuntimeEnvironment.getApplication(),
        handler = Handler(Looper.getMainLooper()),
        inputConnectionProvider = {
            onEditorQuery()
            null
        },
        inputContextProvider = { state },
        anchorProvider = { null },
        configsProvider = { configs },
        showSuggestionBar = { _, _ -> },
        clearSuggestionBar = {},
        requestSurfaceUpdate = {},
        onCommitted = {}
    )
}
