package rocks.pkb.plektra.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingsActivity
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.inputmethod.ui.ClipboardHistoryView
import rocks.pkb.plektra.keyboardThemePresets
import rocks.pkb.plektra.toKeyboardThemeColors
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/** Real Android SQLite, clipboard callbacks, main-thread publication and editor insertion. */
@RunWith(AndroidJUnit4::class)
class ClipboardHistoryDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun largeHistoryAndQueuedCopiesSurviveFailuresAndDatabaseReopening() {
        val name = "clipboard-device-${UUID.randomUUID()}.db"
        val database = ClipboardDatabase(context, name)
        val dao = ClipboardDao(database)
        val worker = Executors.newSingleThreadExecutor()
        val gate = CountDownLatch(1)
        val main = Handler(Looper.getMainLooper())
        val history = ClipboardHistory(dao, worker, { main.post(it) })
        val snapshots = LinkedBlockingQueue<ClipboardHistory.Snapshot>()
        val failures = LinkedBlockingQueue<ClipboardHistory.Operation>()
        history.addListener { snapshots.add(it) }
        history.addFailureListener { failures.add(it) }
        val retention = ClipboardRetention(0, 30)
        val now = System.currentTimeMillis()
        val large = "\u0000" + "ä😀".repeat(500_000) + "\u0000end"
        try {
            dao.insert(now, false, large, false)
            worker.execute { check(gate.await(10, TimeUnit.SECONDS)) }
            history.start(retention)
            history.addClip("queued-on-start", now, false, retention)
            assertEquals(ClipboardHistory.LoadState.LOADING, history.snapshot.loadState)
            gate.countDown()
            val loaded = awaitSnapshot(snapshots) { it.entries.size == 2 }
            assertEquals(large, loaded.entries.single { it.text != "queued-on-start" }.text)
            val queued = loaded.entries.single { it.text == "queued-on-start" }

            worker.submit {
                database.writableDatabase.execSQL(
                    "CREATE TRIGGER reject_delete BEFORE DELETE ON CLIPBOARD BEGIN SELECT RAISE(ABORT, 'blocked'); END"
                )
            }.get(10, TimeUnit.SECONDS)
            history.delete(queued, true, retention)
            assertEquals(ClipboardHistory.Operation.DELETE, failures.poll(10, TimeUnit.SECONDS))
            assertTrue(history.snapshot.entries.any { it.id == queued.id })

            worker.submit { database.writableDatabase.execSQL("DROP TRIGGER reject_delete") }
                .get(10, TimeUnit.SECONDS)
            history.delete(queued, true, retention)
            val remaining = awaitSnapshot(snapshots) { it.entries.size == 1 }
            history.togglePinned(remaining.entries.single(), retention)
            awaitSnapshot(snapshots) { it.entries.singleOrNull()?.isPinned == true }
            worker.submit {
                database.close()
                val reopened = ClipboardDatabase(context, name)
                try {
                    val entry = ClipboardDao(reopened).loadAll().single()
                    assertEquals(large, entry.text)
                    assertTrue(entry.isPinned)
                } finally {
                    reopened.close()
                }
            }.get(10, TimeUnit.SECONDS)
        } finally {
            gate.countDown()
            worker.shutdown()
            check(worker.awaitTermination(10, TimeUnit.SECONDS))
            instrumentation.waitForIdleSync()
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun systemClipboardIsMaskedAndPastesIntoTheEditorWhileLockBlocksAccess() {
        verifyCard("pixel-secret", code = false)
    }

    @Test
    fun otpOnLightThemeStaysReadableUnlessFullMaskIsEnabled() {
        verifyCard("582904", code = true)
    }

    @Test fun eightDigitOtpCanBeFullyMaskedAndRevealedByHolding() {
        verifyCard("05829041", code = true, fullyMasked = true)
    }

    @Test fun fourDigitPinIsHiddenEvenWithDefaultSettings() {
        verifyCard("0712", code = true)
    }

    private fun verifyCard(value: String, code: Boolean, fullyMasked: Boolean = false) {
        val name = "clipboard-device-${UUID.randomUUID()}.db"
        val preferenceNames = mutableSetOf<String>()
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(key: String, mode: Int): android.content.SharedPreferences {
                val isolatedName = "$name-$key"
                preferenceNames += isolatedName
                return super.getSharedPreferences(isolatedName, mode)
            }
        }
        SettingsManager.setClipboardRetentionTime(isolated, 0)
        SettingsManager.setSensitiveClipboardRetentionTime(isolated, 30)
        SettingsManager.setClipboardHistoryEnabled(isolated, true)
        val database = ClipboardDatabase(isolated, name)
        val worker = Executors.newSingleThreadExecutor()
        val main = Handler(Looper.getMainLooper())
        val history = ClipboardHistory(ClipboardDao(database), worker, { main.post(it) })
        val snapshots = LinkedBlockingQueue<ClipboardHistory.Snapshot>()
        history.addListener { snapshots.add(it) }
        val accessible = AtomicBoolean(true)
        val manager = ClipboardHistoryManager(isolated, { accessible.get() }, history)
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        var originalClip: ClipData? = null
        var managerStarted = false
        // Only a focused window is needed; the notes editor would persist its own state into the user's notes.
        val scenario = ActivityScenario.launch(SettingsActivity::class.java)
        try {
            lateinit var editor: EditText
            scenario.onActivity { activity ->
                originalClip = clipboard.primaryClip
                clipboard.setPrimaryClip(ClipData.newPlainText("device-test", value).apply {
                    description.extras = android.os.PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                })
                manager.onCreate()
                managerStarted = true
                editor = EditText(activity).apply { showSoftInputOnFocus = false }
                val theme = if (code) {
                    keyboardThemePresets().first { it.name == "Plektra Light" }.toKeyboardThemeColors()
                } else SettingsManager.getEffectiveKeyboardTheme(
                    isolated,
                    SettingsManager.KeyboardThemeTarget.SOFTWARE
                ).toKeyboardThemeColors()
                val themed = object : ContextWrapper(activity) {
                    override fun getSharedPreferences(key: String, mode: Int) =
                        isolated.getSharedPreferences(key, mode)
                }
                ClipboardPrivacyPreferences.setFullyMaskSensitive(themed, fullyMasked)
                val view = ClipboardHistoryView(themed, manager).apply {
                    themeOverride = theme
                }
                activity.setContentView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(editor)
                    addView(
                        LinearLayout(activity).apply {
                            setBackgroundColor(theme.background)
                            addView(view, LinearLayout.LayoutParams(-1, -1))
                        },
                        LinearLayout.LayoutParams(-1, 600)
                    )
                })
                editor.requestFocus()
                view.setInputConnection(editor.onCreateInputConnection(EditorInfo()))
            }
            val snapshot = awaitSnapshot(snapshots) { it.entries.any { entry -> entry.text == value } }
            val secret = snapshot.entries.single { it.text == value }
            assertTrue(secret.isSensitive)
            val device = UiDevice.getInstance(instrumentation)
            // The card exposes one spoken description. Its child labels are visual only.
            assertEquals(code, secret.isPossibleCode)
            val otp = code && value.length in listOf(6, 8)
            val readable = otp && !fullyMasked
            val preview = when {
                readable -> value
                fullyMasked || value.length < 5 -> "••••••"
                else -> value.first() + "••••••" + value.last()
            }
            val spoken = when {
                readable -> value
                fullyMasked || value.length < 5 -> context.getString(R.string.clipboard_privacy_a11y_fully_masked)
                else -> context.getString(R.string.clipboard_privacy_a11y_masked_bounds, value.take(1), value.takeLast(1))
            }
            assertTrue(device.wait(Until.hasObject(By.descContains(spoken)), 10_000))
            assertEquals(readable, device.hasObject(By.descContains(value)))
            if (!readable) assertFalse(device.hasObject(By.text(value)))
            scenario.onActivity { assertEquals("", editor.text.toString()) }

            scenario.onActivity { activity ->
                val labels = activity.window.decorView.allViews.filterIsInstance<TextView>()
                    .filter { it.isShown }.map { it.text.toString() }.toList()
                assertTrue(preview in labels)
                if (code) {
                    val row = activity.window.decorView.allViews.filterIsInstance<SensitiveClipboardCardView>()
                        .single { it.isShown && it.boundEntry == secret }
                    val surface = requireNotNull((row.background as GradientDrawable).color).defaultColor
                    val texts = row.allViews.filterIsInstance<TextView>().filter { it.isShown }.toList()
                    val time = ClipboardPrivacyUi.formatCopyTime(activity, secret.timeStamp)
                    val timeView = texts.single { it.text.contains(time) }
                    val lines = requireNotNull(timeView.layout)
                    assertTrue("Full copy time", (0 until lines.lineCount).all { lines.getEllipsisCount(it) == 0 })
                    val badge = if (otp) R.string.clipboard_privacy_otp_label else R.string.clipboard_privacy_possible_code_label
                    assertTrue(context.getString(badge) in labels)
                    for (label in texts) {
                        val fill = (label.background as? GradientDrawable)?.color?.defaultColor
                        val background = if (fill == null) surface else ColorUtils.compositeColors(fill, surface)
                        assertTrue("Code card contrast", ColorUtils.calculateContrast(label.currentTextColor, background) >= 4.5)
                    }
                }
                assertEquals(readable, value in labels)
            }

            val card = requireNotNull(device.findObject(By.descContains(spoken))).visibleCenter
            val downTime = SystemClock.uptimeMillis()
            fun send(action: Int) {
                val event = MotionEvent.obtain(
                    downTime, SystemClock.uptimeMillis(), action, card.x.toFloat(), card.y.toFloat(), 0
                )
                try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
            }
            send(MotionEvent.ACTION_DOWN)
            try {
                if (readable) SystemClock.sleep(900)
                assertTrue(device.wait(Until.hasObject(By.descContains(value)), 5_000))
            } finally {
                send(MotionEvent.ACTION_UP)
            }
            assertTrue(device.wait(Until.hasObject(By.descContains(spoken)), 5_000))
            assertEquals(readable, device.hasObject(By.descContains(value)))
            scenario.onActivity { assertEquals("", editor.text.toString()) }
            assertTrue(device.click(card.x, card.y))
            assertTrue(device.wait(Until.hasObject(By.clazz(EditText::class.java).text(value)), 5_000))
            scenario.onActivity {
                assertEquals(value, editor.text.toString())
                editor.setText("")
                accessible.set(false)
                manager.refreshAccessState()
                manager.pasteEntry(secret, editor.onCreateInputConnection(EditorInfo()))
                assertEquals("", editor.text.toString())
            }
            assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.clipboard_locked_state))), 10_000))
            scenario.onActivity {
                accessible.set(true)
                manager.refreshAccessState()
                clipboard.setPrimaryClip(ClipData.newPlainText("device-test", "pixel-normal"))
            }
            val copied = awaitSnapshot(snapshots) { it.entries.any { entry -> entry.text == "pixel-normal" } }
                .entries.single { it.text == "pixel-normal" }
            scenario.onActivity { manager.toggleClipPinned(copied) }
            val pinned = awaitSnapshot(snapshots) { it.entries.any { entry -> entry.id == copied.id && entry.isPinned } }
                .entries.single { it.id == copied.id }
            scenario.onActivity { manager.removeEntry(pinned, force = true) }
            awaitSnapshot(snapshots) { it.entries.none { entry -> entry.id == copied.id } }
        } finally {
            scenario.onActivity {
                if (managerStarted) manager.onDestroy()
                originalClip?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
            }
            scenario.close()
            worker.shutdown()
            check(worker.awaitTermination(10, TimeUnit.SECONDS))
            instrumentation.waitForIdleSync()
            database.close()
            context.deleteDatabase(name)
            preferenceNames.forEach(context::deleteSharedPreferences)
        }
    }

    private fun awaitSnapshot(
        snapshots: LinkedBlockingQueue<ClipboardHistory.Snapshot>,
        predicate: (ClipboardHistory.Snapshot) -> Boolean
    ): ClipboardHistory.Snapshot {
        val deadline = SystemClock.elapsedRealtime() + 15_000L
        while (true) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            val snapshot = if (remaining > 0) snapshots.poll(remaining, TimeUnit.MILLISECONDS) else null
            checkNotNull(snapshot) { "Clipboard state did not arrive before the deadline" }
            check(snapshot.loadState != ClipboardHistory.LoadState.ERROR) { "History failed to load" }
            if (predicate(snapshot)) return snapshot
        }
    }
}
