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
import android.view.inputmethod.InputConnection
import rocks.pkb.plektra.core.InputContextState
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
        val inputConnection = mock(InputConnection::class.java)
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
        verify(inputConnection).deleteSurroundingText(4, 0)
        verify(inputConnection).commitText("Regards ", 1)
    }

    @Test
    fun prefixSpaceOptionAcceptsHighlightedNonExactMatchAndKeepsSpace() {
        val inputConnection = mock(InputConnection::class.java)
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
        verify(inputConnection).deleteSurroundingText(3, 0)
        verify(inputConnection).commitText("Regards ", 1)
    }

    @Test
    fun snippetPlaceholdersAreFilledAsTheSnippetExpands() {
        val inputConnection = mock(InputConnection::class.java)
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
        val inputConnection = mock(InputConnection::class.java)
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
        val inputConnection = mock(InputConnection::class.java)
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
        val inputConnection = mock(InputConnection::class.java)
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
        val inputConnection = mock(InputConnection::class.java)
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
