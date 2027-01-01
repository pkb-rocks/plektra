package rocks.pkb.plektra.clipboard

import android.app.Activity
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.Looper
import android.view.View
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.net.Uri
import rocks.pkb.plektra.SettingLinkIds
import rocks.pkb.plektra.SettingLinkRegistry
import rocks.pkb.plektra.SettingsDestination
import java.time.Duration
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.widget.FrameLayout
import android.widget.TextView
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.inputmethod.ui.ClipboardHistoryView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ClipboardHistoryPrivacyTest {
    private lateinit var context: Context
    private lateinit var clipboardManager: ClipboardManager
    private lateinit var accessPolicy: MutableAccessPolicy
    private lateinit var historyManager: ClipboardHistoryManager
    private lateinit var store: ClipboardTestStore

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        SettingsManager.setClipboardHistoryEnabled(context, true)
        SettingsManager.setClipboardRetentionTime(context, 0)
        SettingsManager.setSensitiveClipboardRetentionTime(context, 30)
        clipboardManager = context.getSystemService(ClipboardManager::class.java)
        clipboardManager.clearPrimaryClip()
        accessPolicy = MutableAccessPolicy(accessible = true)
        store = ClipboardTestStore(context, "clipboard-privacy-test.db")
        historyManager = ClipboardHistoryManager(context, accessPolicy, store.history) { store.now }
        historyManager.onCreate()
        store.settle()
    }

    @After
    fun tearDown() {
        accessPolicy.accessible = true
        historyManager.onDestroy()
        ClipboardPrivacyPreferences.setFullyMaskSensitive(context, false)
        store.close()
        clipboardManager.clearPrimaryClip()
        SettingsManager.setClipboardHistoryEnabled(context, true)
        SettingsManager.setClipboardRetentionTime(context, 0)
        SettingsManager.setSensitiveClipboardRetentionTime(context, 30)
    }

    @Test
    fun systemPolicyFailsClosedWhileLockedOrScreenIsOff() {
        val keyguardManager = context.getSystemService(KeyguardManager::class.java)
        val powerManager = context.getSystemService(PowerManager::class.java)
        val policy = SystemClipboardHistoryAccessPolicy(context)

        @Suppress("DEPRECATION")
        shadowOf(powerManager).setIsInteractive(true)
        shadowOf(keyguardManager).setIsDeviceLocked(false)
        assertTrue(policy.isHistoryAccessible())

        shadowOf(keyguardManager).setIsDeviceLocked(true)
        assertFalse(policy.isHistoryAccessible())

        shadowOf(keyguardManager).setIsDeviceLocked(false)
        @Suppress("DEPRECATION")
        shadowOf(powerManager).setIsInteractive(false)
        assertFalse(policy.isHistoryAccessible())
    }

    @Test
    fun clipboardChangesWhileLockedAreNotCaptured() {
        copyToSystemClipboard("visible-secret")
        historyManager.onPrimaryClipChanged()
        store.settle()
        assertEquals(1, historyManager.getHistorySize())

        setAccessible(false)
        copyToSystemClipboard("locked-secret")
        historyManager.onPrimaryClipChanged()
        store.settle()

        assertEquals(0, historyManager.getHistorySize())
        assertTrue(historyManager.getHistoryEntries().isEmpty())

        setAccessible(true)
        assertEquals(listOf("visible-secret"), historyManager.getHistoryEntries().map { it.text })
        assertEquals(listOf("visible-secret"), store.rows().map { it.text })
    }

    @Test
    fun sensitiveClipboardRemainsPasteableWithoutExposingItsPreview() {
        copyToSystemClipboard("ordinary-text")
        clipboardManager.setPrimaryClip(ClipData.newPlainText("credential", "test-secret").apply {
            description.extras = android.os.PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        })
        // ShadowClipboardManager uses uptime (100 ms) for the timestamp; Android
        // uses wall-clock time. Match the real service before exercising retention.
        org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
            clipboardManager.primaryClip!!.description, "setTimestamp",
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, store.now))
        historyManager.onPrimaryClipChanged()
        store.settle()
        assertTrue(clipboardManager.primaryClip!!.description.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
        assertEquals(2, historyManager.getHistorySize())
        val entry = requireNotNull(historyManager.getHistoryEntries().firstOrNull { it.isSensitive })
        assertEquals("test-secret", entry.text)
        val connection = RecordingInputConnection(context)
        historyManager.pasteEntry(entry, connection)
        assertEquals(listOf("test-secret"), connection.committedTexts)
        historyManager.toggleClipPinned(entry)
        store.settle()
        assertFalse(historyManager.getHistoryEntryContent(entry.id)!!.isPinned)

        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val view = ClipboardHistoryView(activity, historyManager)
        activity.setContentView(view)
        shadowOf(Looper.getMainLooper()).idle()
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(visibleTexts(view).contains("test-secret"))
        assertFalse(visibleContentDescriptions(view).contains("test-secret"))
        assertTrue(visibleTexts(view).contains("t••••••t"))
        setAccessible(false)
        historyManager.pasteEntry(entry, connection)
        assertEquals(listOf("test-secret"), connection.committedTexts)
    }

    @Test fun privacySettingsAreSearchableAndResolveToTheirOwnAdvancedRows() {
        for (id in listOf(SettingLinkIds.ADVANCED_CLIPBOARD_FULLY_MASK_SENSITIVE,
                SettingLinkIds.ADVANCED_CLIPBOARD_DELETE_CODE_AFTER_PASTE)) {
            val entry = requireNotNull(SettingLinkRegistry.byId(id))
            assertTrue(entry.isAvailable(context))
            assertEquals(SettingsDestination.Advanced, entry.route.destination)
            assertEquals(id, SettingLinkRegistry.visibleTarget(context, entry).id)
            assertEquals(id, SettingLinkRegistry.parseSettingLinkUri(Uri.parse(SettingLinkRegistry.buildLink(id))))
            assertTrue(SettingLinkRegistry.keywordsById.containsKey(id))
        }
    }

    @Test fun fullyMaskedPreferenceProtectsVisibleOtpsAndTheirAccessibilityLabels() {
        val otp = "01234567"
        store.history.addClip(otp, store.now, true, ClipboardRetention(0, 30))
        store.settle()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val root = ClipboardHistoryView(activity, historyManager)
        activity.setContentView(root)
        store.settle()
        root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        store.settle()
        assertTrue(otp in visibleTexts(root))
        assertTrue(visibleContentDescriptions(root).any { otp in it })
        ClipboardPrivacyPreferences.setFullyMaskSensitive(context, true)
        store.settle()
        assertTrue("••••••" in visibleTexts(root))
        assertFalse(otp in visibleTexts(root))
        assertFalse(visibleContentDescriptions(root).any { otp in it })
    }

    @Test fun revealIsTemporaryAndDraggingAwayCannotPaste() {
        store.history.addClip("1a3456", store.now, true, ClipboardRetention(0, 30))
        store.settle()
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val activity = controller.get()
        val connection = RecordingInputConnection(context)
        val root = ClipboardHistoryView(activity, historyManager)
        root.setInputConnection(connection)
        activity.setContentView(root)
        val main = shadowOf(Looper.getMainLooper())
        main.idle()
        root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        controller.windowFocusChanged(true)
        main.idleFor(Duration.ofMillis(250))
        // Robolectric leaves even an attached, focused activity window marked GONE.
        val info = org.robolectric.util.ReflectionHelpers.getField<Any>(root, "mAttachInfo")
        org.robolectric.util.ReflectionHelpers.setField(info, "mWindowVisibility", View.VISIBLE)
        root.dispatchWindowVisibilityChanged(View.VISIBLE)
        val body = requireNotNull(findBody(root))
        fun touch(action: Int, x: Float = 12f) {
            val now = android.os.SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(now, now, action, x, 12f, 0)
            try { assertTrue(body.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        val wait = Duration.ofMillis(ViewConfiguration.getLongPressTimeout().toLong() + 10)
        fun assertHidden() {
            assertFalse(visibleTexts(root).contains("1a3456"))
            assertFalse(visibleContentDescriptions(root).any { it.contains("1a3456") })
        }
        assertTrue(visibleTexts(root).contains("1••••••6"))
        touch(MotionEvent.ACTION_DOWN)
        main.idleFor(wait)
        assertTrue(visibleTexts(root).contains("1a3456"))
        touch(MotionEvent.ACTION_MOVE, -100f)
        touch(MotionEvent.ACTION_UP, -100f)
        assertHidden()
        assertTrue(connection.committedTexts.isEmpty())
        touch(MotionEvent.ACTION_DOWN)
        main.idleFor(wait)
        touch(MotionEvent.ACTION_CANCEL)
        assertHidden()
        touch(MotionEvent.ACTION_DOWN)
        root.onWindowFocusChanged(false)
        main.idleFor(wait)
        assertHidden()
        touch(MotionEvent.ACTION_CANCEL)
        root.onWindowFocusChanged(true)
        assertTrue(body.performAccessibilityAction(R.id.action_clipboard_toggle_reveal, null))
        assertTrue(visibleTexts(root).contains("1a3456"))
        main.idleFor(Duration.ofSeconds(6))
        assertHidden()
        ClipboardPrivacyPreferences.setFullyMaskSensitive(context, true)
        main.idle()
        assertTrue(visibleTexts(root).contains("••••••"))
        body.performClick()
        assertEquals(listOf("1a3456"), connection.committedTexts)
        touch(MotionEvent.ACTION_DOWN)
        main.idleFor(wait)
        assertTrue(visibleTexts(root).contains("1a3456"))
        store.history.addClip("second", ++store.now, false, ClipboardRetention(0, 30))
        store.settle()
        assertHidden()
        touch(MotionEvent.ACTION_UP)
        assertEquals(listOf("1a3456"), connection.committedTexts)
        setAccessible(false)
        assertHidden()
    }

    private fun findBody(view: View): View? {
        if (view is SensitiveClipboardCardView) return view.getChildAt(0)
        if (view is ViewGroup) for (i in 0 until view.childCount) {
            findBody(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    @Test fun popupRemasksOnNewCopyDuringHold() {
        val retention = ClipboardRetention(0, 30)
        store.history.addClip("1a3456", store.now, true, retention)
        store.settle()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        activity.setContentView(FrameLayout(activity))
        val popup = ClipboardHistoryPopupView(activity, historyManager)
        var pasted = false
        popup.setOnItemClickListener { pasted = true }
        try {
            popup.show()
            store.settle()
            val root = org.robolectric.util.ReflectionHelpers.getField<View>(popup, "contentView")
            val body = requireNotNull(findBody(root))
            val now = android.os.SystemClock.uptimeMillis()
            fun dispatch(action: Int) {
                val event = MotionEvent.obtain(now, android.os.SystemClock.uptimeMillis(), action, 2f, 2f, 0)
                try { body.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            dispatch(MotionEvent.ACTION_DOWN)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout() + 10L))
            assertTrue(visibleTexts(root).contains("1a3456"))
            store.history.addClip("second", ++store.now, false, retention)
            store.settle()
            dispatch(MotionEvent.ACTION_UP)
            assertFalse(pasted)
            assertTrue(visibleTexts(root).contains("1••••••6"))
            assertFalse(visibleTexts(root).contains("1a3456"))
            assertFalse(visibleTexts(body).contains("1a3456"))
            assertFalse(visibleContentDescriptions(root).any { it.contains("1a3456") })
        } finally {
            popup.dismiss()
        }
    }

    @Test fun removedCodeIsNotImportedAgainFromTheSameSystemCopy() {
        val clip = ClipData.newPlainText("test", "567890").apply {
            description.extras = android.os.PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        clipboardManager.setPrimaryClip(clip)
        fun stamp(value: Long) {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                clipboardManager.primaryClip!!.description, "setTimestamp",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, value))
            historyManager.onPrimaryClipChanged()
            store.settle()
        }
        stamp(store.now)
        // The second copy has no metadata, but the history protects it as a duplicate.
        copyToSystemClipboard("567890")
        stamp(++store.now)
        assertTrue(historyManager.getHistoryEntries().single().isSensitive)
        store.history.addClip("older-secret", store.now - 100, true, ClipboardRetention(0, 30))
        store.settle()
        // Removing an older history item must not forget the deleted system copy.
        val entries = historyManager.getHistoryEntries()
        assertEquals(2, entries.size)
        entries.forEach { historyManager.removeEntry(it) }
        store.settle()
        assertNull(clipboardManager.primaryClip)
        historyManager.onDestroy()
        historyManager = ClipboardHistoryManager(context, accessPolicy, store.restart()) { store.now }
        historyManager.onCreate()
        store.settle()
        // Simulate another callback for the original system copy after a restart.
        clipboardManager.removePrimaryClipChangedListener(historyManager)
        copyToSystemClipboard("567890")
        stamp(store.now)
        assertTrue(store.rows().isEmpty())
        stamp(++store.now)
        assertEquals("567890", store.rows().single().text)
    }

    @Test fun unlockAfterImeServiceRecreationClearsTheExpiredSystemCopy() {
        clipboardManager.removePrimaryClipChangedListener(historyManager)
        clipboardManager.setPrimaryClip(ClipData.newPlainText("test", "121245").apply {
            description.extras = android.os.PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        })
        org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
            clipboardManager.primaryClip!!.description, "setTimestamp",
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, store.now))
        historyManager.onPrimaryClipChanged()
        store.settle()
        assertTrue(historyManager.getHistoryEntries().single().isOtp)
        setAccessible(false)
        store.now += 60_000
        store.history.purgeExpired(ClipboardRetention(0, 30))
        store.settle()
        assertTrue(store.rows().isEmpty())
        assertTrue(clipboardManager.hasPrimaryClip())
        historyManager.onDestroy()
        historyManager = ClipboardHistoryManager(context, accessPolicy, store.history) { store.now }
        historyManager.onCreate()
        setAccessible(true)
        store.settle()
        assertNull(clipboardManager.primaryClip)
    }

    @Test fun recyclingTheIdWhileEditingClosesTheDraftWithoutSaving() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        var saved = false
        val panel = NormalEntryDetailOverlay(
            activity, usesExternalImeHost = { true }, readPasteText = { null },
            onEditModeChanged = {}, onSaveEdit = { _, _ -> saved = true },
            onTogglePin = {}, onDelete = {}, onDismissed = {}
        )
        activity.setContentView(panel)
        val old = ClipboardHistoryEntry(1, store.now, false, "original")
        panel.showEdit(old, NormalDetailPalette.popupDefault(activity))
        assertTrue(panel.handleTextInput(" draft"))
        panel.syncWithEntries(listOf(old.copy()))
        assertTrue(panel.isEditing)
        panel.syncWithEntries(listOf(old.copy(text = "replacement", timeStamp = store.now + 1)))
        assertFalse(panel.isShowing)
        assertFalse(panel.isEditing)
        assertFalse(saved)
        assertNull(panel.editor.connection())
    }

    @Test fun recycledRowIdCannotRedirectQueuedOrVisibleActions() {
        val retention = ClipboardRetention(0, 30)
        store.history.addClip("old", store.now, false, retention)
        store.settle()
        val old = historyManager.getHistoryEntries().single()
        historyManager.removeEntry(old)
        store.history.addClip("different", ++store.now, false, retention)
        historyManager.toggleClipPinned(old)
        historyManager.removeEntry(old, force = true)
        store.settle()
        val replacement = historyManager.getHistoryEntries().single()
        assertEquals(old.id, replacement.id)
        assertFalse(replacement.isPinned)
        val editor = RecordingInputConnection(context)
        historyManager.pasteEntry(old, editor)
        historyManager.removeEntry(old, force = true)
        store.settle()
        assertTrue(editor.committedTexts.isEmpty())
        assertEquals("different", store.rows().single().text)
    }

    @Test fun previewCountsGraphemesAndHidesShortValues() {
        fun masked(value: String, fully: Boolean = false) =
            ClipboardHistoryEntry(1, 0, false, value, true).maskedPreview(fully)
        assertEquals("••••••", masked(" 1234 "))
        assertEquals("••••••", masked("👩‍💻abc"))
        assertEquals("👩‍💻••••••e\u0301", masked(" 👩‍💻abce\u0301 "))
        assertEquals("••••••", masked("1234"))
        assertEquals("••••••", masked("𝟙𝟚𝟛𝟜"))
        assertEquals("1••••••5", masked("12345"))
        assertEquals("1••••••7", masked("1234567"))
        assertEquals("1••••••6", masked("12-456"))
        for (text in listOf("012345", "12345678", "٠١٢٣٤٥", "𝟙𝟚𝟛𝟜𝟝𝟞")) {
            val ordinary = ClipboardHistoryEntry(1, 0, false, text)
            assertFalse(ordinary.isOtp)
            assertFalse(ordinary.isPossibleCode)
            assertEquals(text, ordinary.maskedPreview(true))
            assertTrue(ordinary.copy(isSensitive = true).isOtp)
            assertEquals(text, masked(text))
            assertEquals("••••••", masked(text, true))
        }
    }

    @Test fun sensitiveCodesExpireOnDiskIncludingRestartAndStaleClipboardReads() {
        val retention = ClipboardRetention(0, 120)
        val start = store.now
        store.history.addClip("123456", start, true, retention)
        store.history.addClip("3456", start, false, retention)
        store.history.addClip("123456789", start, true, retention)
        store.settle()
        assertEquals(start + 60_000, store.history.snapshot.nextExpiry)
        store.now += 60_000
        store.history.purgeExpired(retention)
        store.history.addClip("123456", start, true, retention)
        store.settle()
        assertEquals(setOf("3456", "123456789"), store.rows().map { it.text }.toSet())
        store.store("0021", start, sensitive = true)
        store.restart().start(retention)
        store.settle()
        assertEquals(setOf("3456", "123456789"), store.rows().map { it.text }.toSet())
    }

    @Test fun delayedUntaggedDuplicateStaysSensitiveAcrossExpiryAndWake() {
        val retention = ClipboardRetention(0, 30)
        store.history.addClip("567890", store.now, true, retention)
        store.settle()
        store.now += 59_000
        store.history.purgeExpired(retention)
        store.history.addClip("567890", store.now, false, retention)
        store.now += 1_001
        store.settle()
        assertTrue(store.rows().single().sensitive)
        assertTrue(historyManager.getHistoryEntries().single().isPossibleCode)
        context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        store.settle()
        store.now += 60_000
        context.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        store.settle()
        assertTrue(store.rows().isEmpty())
    }

    @Test fun queuedCopiesInheritProtectionBeforeFirstPublication() {
        val retention = ClipboardRetention(0, 30)
        store.history.addClip("567890", store.now, true, retention)
        store.worker.runAll()
        store.now += 59_000
        store.history.addClip("567890", store.now, false, retention)
        store.now += 1_001
        store.settle()
        assertTrue(store.rows().single().sensitive)
    }

    @Test fun optionalCodeDeletionRequiresSuccessfulPaste() {
        val prefs = SettingsManager.getPreferences(context)
        clipboardManager.removePrimaryClipChangedListener(historyManager)
        clipboardManager.setPrimaryClip(ClipData.newPlainText("test", "123123").apply {
            description.extras = android.os.PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        })
        org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
            clipboardManager.primaryClip!!.description, "setTimestamp",
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, store.now))
        historyManager.onPrimaryClipChanged()
        store.settle()
        val entry = historyManager.getHistoryEntries().single()
        historyManager.pasteEntry(entry, RecordingInputConnection(context))
        store.settle()
        assertEquals(1, store.rows().size)
        prefs.edit().putBoolean("clipboard_delete_code_after_paste", true).commit()
        try {
            historyManager.pasteEntry(entry, object : BaseInputConnection(View(context), true) {
                override fun commitText(text: CharSequence?, newCursorPosition: Int) = false
            })
            store.settle()
            assertEquals(1, store.rows().size)
            // The input connection acknowledged the call, but the editor filtered the code.
            historyManager.pasteEntry(entry, object : BaseInputConnection(View(context), true) {
                override fun commitText(text: CharSequence?, newCursorPosition: Int) = true
            })
            store.settle()
            assertEquals(1, store.rows().size)
            val field = android.widget.EditText(context).apply {
                filters = arrayOf(android.text.InputFilter.LengthFilter(6))
                setText("123")
                setSelection(3)
            }
            val connection = requireNotNull(field.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
            historyManager.pasteEntry(entry, connection)
            store.settle()
            // The final text looks like the code, but only three digits were inserted.
            assertEquals("123123", field.text.toString())
            assertEquals(1, store.rows().size)
            assertTrue(clipboardManager.hasPrimaryClip())
            field.setText("")
            field.setSelection(0)
            historyManager.pasteEntry(entry, connection)
            store.settle()
            assertEquals("123123", field.text.toString())
            assertTrue(store.rows().isEmpty())
            assertNull(clipboardManager.primaryClip)
        } finally {
            prefs.edit().remove("clipboard_delete_code_after_paste").commit()
        }
    }

    @Test
    fun separateTimersExpireSensitiveEntriesEvenWithUnlimitedNormalHistory() {
        SettingsManager.setClipboardRetentionTime(context, 0)
        SettingsManager.setSensitiveClipboardRetentionTime(context, 120)
        val history = store.history
        val retention = ClipboardRetention(0, 120)
        val now = store.now
        history.addClip("old-normal", now - 90 * 24 * 60 * 60_000L, false, retention)
        history.addClip("expired-secret", now - 31 * 60_000L, true, retention)
        history.addClip("fresh-secret", now - 5 * 60_000L, true, retention)
        store.settle()
        val expired = requireNotNull(historyManager.getHistoryEntries().firstOrNull { it.text == "expired-secret" })
        SettingsManager.setSensitiveClipboardRetentionTime(context, 30)
        val connection = RecordingInputConnection(context)
        // The shorter retention applies to reads and paste before any cleanup ran.
        historyManager.pasteEntry(expired, connection)
        assertTrue(connection.committedTexts.isEmpty())
        setAccessible(false)
        // Cleanup must still run while the screen is locked.
        historyManager.onHistoryOpened()
        store.settle()
        setAccessible(true)
        assertEquals(setOf("old-normal", "fresh-secret"), historyManager.getHistoryEntries().map { it.text }.toSet())
        assertEquals(setOf("old-normal", "fresh-secret"), store.rows().map { it.text }.toSet())
        SettingsManager.setClipboardRetentionTime(context, 24 * 60)
        assertEquals(1, historyManager.getHistorySize())
    }

    @Test
    fun duplicateCopiesCannotDowngradeSensitivity() {
        val retention = ClipboardRetention(0, 30)
        val now = store.now
        store.history.addClip("duplicate-secret", now, false, retention)
        store.settle()
        historyManager.toggleClipPinned(historyManager.getHistoryEntries().single())
        store.settle()
        assertTrue(historyManager.getHistoryEntries().single().isPinned)
        store.history.addClip("duplicate-secret", now + 1, true, retention)
        store.history.addClip("duplicate-secret", now + 2, false, retention)
        store.settle()
        val entry = historyManager.getHistoryEntries().single()
        assertTrue(entry.isSensitive)
        assertFalse(entry.isPinned)
        assertEquals(listOf(ClipboardTestStore.Row(entry.id, "duplicate-secret", pinned = false, sensitive = true)), store.rows())
    }

    @Test
    fun databaseUpgradePreservesExistingClipsAndDefaultsThemToNormal() {
        android.database.sqlite.SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE CLIPBOARD (ID INTEGER PRIMARY KEY, TIMESTAMP INTEGER NOT NULL, PINNED TINYINT NOT NULL, TEXT TEXT)")
            db.execSQL("INSERT INTO CLIPBOARD VALUES (1, 123, 0, 'existing-text')")
            ClipboardDatabase.getInstance(context).onUpgrade(db, 1, 2)
            db.rawQuery("SELECT TEXT, SENSITIVE FROM CLIPBOARD", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("existing-text", cursor.getString(0))
                assertEquals(0, cursor.getInt(1))
            }
        }
    }

    @Test
    fun retentionDefaultsAndSensitiveBoundsAreIndependent() {
        val prefs = SettingsManager.getPreferences(context)
        prefs.edit().remove("clipboard_retention_time").remove("sensitive_clipboard_retention_time").commit()
        assertEquals(0L, SettingsManager.getClipboardRetentionTime(context))
        assertEquals(30L, SettingsManager.getSensitiveClipboardRetentionTime(context))
        SettingsManager.setSensitiveClipboardRetentionTime(context, 0)
        assertEquals(1L, SettingsManager.getSensitiveClipboardRetentionTime(context))
        SettingsManager.setSensitiveClipboardRetentionTime(context, 999)
        assertEquals(120L, SettingsManager.getSensitiveClipboardRetentionTime(context))
    }

    @Test
    fun allHistoryActionsAreBlockedWhileLocked() {
        copyToSystemClipboard("protected-secret")
        historyManager.onPrimaryClipChanged()
        store.settle()
        val entry = historyManager.getHistoryEntries().single()
        val inputConnection = RecordingInputConnection(context)

        setAccessible(false)
        historyManager.toggleClipPinned(entry)
        historyManager.editEntry(entry, "blocked")
        historyManager.removeEntry(entry, force = true)
        historyManager.clearHistory()
        historyManager.pasteText(entry.text, inputConnection)
        historyManager.pasteEntry(entry, inputConnection)
        store.settle()

        assertNull(historyManager.getHistoryEntryContent(entry.id))
        assertTrue(inputConnection.committedTexts.isEmpty())

        setAccessible(true)
        assertEquals(listOf(entry), historyManager.getHistoryEntries())
    }

    @Test
    fun accessListenersReceiveOnlyRealStateTransitions() {
        val states = mutableListOf<Boolean>()
        historyManager.addAccessStateListener(states::add)

        setAccessible(false)
        historyManager.refreshAccessState()
        setAccessible(true)

        assertEquals(listOf(false, true), states)
    }

    @Test
    fun screenOffBroadcastFailsClosedBeforeSystemStateCatchesUp() {
        val states = mutableListOf<Boolean>()
        historyManager.addAccessStateListener(states::add)

        context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(historyManager.isHistoryAccessible())
        assertEquals(listOf(false), states)

        context.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(historyManager.isHistoryAccessible())
        assertEquals(listOf(false, true), states)
    }

    @Test
    fun inlineHistoryReplacesSensitiveRowsWithLockedMessage() {
        copyToSystemClipboard("view-secret")
        historyManager.onPrimaryClipChanged()
        store.settle()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val view = ClipboardHistoryView(activity, historyManager)
        activity.setContentView(view)
        shadowOf(Looper.getMainLooper()).idle()
        view.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(visibleTexts(view).contains("view-secret"))

        setAccessible(false)

        val lockedTexts = visibleTexts(view)
        assertFalse(lockedTexts.contains("view-secret"))
        assertTrue(lockedTexts.contains(context.getString(R.string.clipboard_locked_state)))
        assertFalse(visibleContentDescriptions(view).contains("view-secret"))
    }

    @Test
    fun popupHistoryReplacesSensitiveRowsImmediatelyWhenLocked() {
        copyToSystemClipboard("popup-secret")
        historyManager.onPrimaryClipChanged()
        store.settle()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        activity.setContentView(FrameLayout(activity))
        val popup = ClipboardHistoryPopupView(activity, historyManager)

        try {
            popup.show()
            shadowOf(Looper.getMainLooper()).idle()
            val contentView = popup.javaClass.getDeclaredField("contentView").run {
                isAccessible = true
                get(popup) as View
            }
            assertTrue(visibleTexts(contentView).contains("popup-secret"))

            setAccessible(false)

            val lockedTexts = visibleTexts(contentView)
            assertFalse(lockedTexts.contains("popup-secret"))
            assertFalse(lockedTexts.contains(context.getString(R.string.clipboard_clear_all)))
            assertTrue(lockedTexts.contains(context.getString(R.string.clipboard_locked_state)))
            assertFalse(visibleContentDescriptions(contentView).contains("popup-secret"))
        } finally {
            popup.dismiss()
        }
    }

    private fun copyToSystemClipboard(text: String) {
        clipboardManager.setPrimaryClip(ClipData.newPlainText("test", text))
    }

    private fun setAccessible(accessible: Boolean) {
        accessPolicy.accessible = accessible
        historyManager.refreshAccessState()
    }

    private fun visibleTexts(view: View): List<String> {
        if (view.visibility != View.VISIBLE) return emptyList()
        return when (view) {
            is TextView -> listOf(view.text.toString())
            is ViewGroup -> (0 until view.childCount).flatMap { visibleTexts(view.getChildAt(it)) }
            else -> emptyList()
        }
    }

    private fun visibleContentDescriptions(view: View): List<String> {
        if (view.visibility != View.VISIBLE) return emptyList()
        val own = view.contentDescription?.toString()?.let(::listOf).orEmpty()
        return if (view is ViewGroup) {
            own + (0 until view.childCount).flatMap { visibleContentDescriptions(view.getChildAt(it)) }
        } else {
            own
        }
    }

    private class MutableAccessPolicy(var accessible: Boolean) : ClipboardHistoryAccessPolicy {
        override fun isHistoryAccessible(): Boolean = accessible
    }

    private class RecordingInputConnection(context: Context) :
        BaseInputConnection(View(context), true) {
        val committedTexts = mutableListOf<String>()

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            committedTexts += text?.toString().orEmpty()
            return super.commitText(text, newCursorPosition)
        }
    }
}
