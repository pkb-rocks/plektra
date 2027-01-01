package rocks.pkb.plektra.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingsActivity
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.inputmethod.ui.ClipboardHistoryView

@RunWith(AndroidJUnit4::class)
class ClipboardEntryDetailDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val device by lazy { UiDevice.getInstance(instrumentation) }

    @Test
    fun longPressScrollEditAndSavePreservePinAndOriginalSystemCopy() {
        val context = instrumentation.targetContext
        val name = "clipboard-detail-${UUID.randomUUID()}"
        val preferences = ConcurrentHashMap.newKeySet<String>()
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(key: String, mode: Int): SharedPreferences {
                val unique = "$name-$key"
                preferences.add(unique)
                return super.getSharedPreferences(unique, mode)
            }
        }
        SettingsManager.setClipboardHistoryEnabled(isolated, true)
        SettingsManager.setClipboardRetentionTime(isolated, 0)
        val worker = Executors.newSingleThreadExecutor()
        val database = ClipboardDatabase(isolated, name)
        val main = Handler(Looper.getMainLooper())
        val history = ClipboardHistory(ClipboardDao(database), worker, { main.post(it) })
        val manager = ClipboardHistoryManager(isolated, { true }, history)
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val source = (1..80).joinToString("\n") { "Test line $it with äöü" }
        val suffix = "\nEdited at the end ✓"
        val edited = source + suffix
        val scenario = ActivityScenario.launch(SettingsActivity::class.java)
        var original: ClipData? = null
        var copiedAt = 0L
        var started = false
        lateinit var target: EditText
        lateinit var panel: ClipboardHistoryView
        val editStates = mutableListOf<Boolean>()

        fun tap(label: Int) {
            val text = panel.context.getString(label)
            val button = requireNotNull(device.wait(Until.findObject(By.text(text)), 8_000)) {
                "Missing clipboard detail action $label"
            }
            button.click()
            instrumentation.waitForIdleSync()
        }

        fun card(text: String, pinned: Boolean) = requireNotNull(
            device.wait(Until.findObject(By.desc(
                if (pinned) panel.context.getString(R.string.clipboard_privacy_pinned_a11y, text) else text
            )), 8_000)
        ) { "Expected clipboard card was not visible" }

        fun openDetail(text: String, pinned: Boolean) {
            val point = card(text, pinned).visibleCenter
            val down = SystemClock.uptimeMillis()
            fun send(action: Int) {
                val event = MotionEvent.obtain(
                    down, SystemClock.uptimeMillis(), action, point.x.toFloat(), point.y.toFloat(), 0
                )
                try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
            }
            send(MotionEvent.ACTION_DOWN)
            try {
                SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 200L)
            } finally {
                send(MotionEvent.ACTION_UP)
            }
            val title = panel.context.getString(R.string.clipboard_entry_detail_title)
            assertTrue("Long press did not open details", device.wait(Until.hasObject(By.text(title)), 5_000))
        }

        fun assertSystemCopyUnchanged() {
            val current = requireNotNull(clipboard.primaryClip)
            assertEquals(copiedAt, current.description.timestamp)
            assertTrue("Saving history replaced the system text", current.getItemAt(0).text.toString() == source)
        }

        try {
            scenario.onActivity { activity ->
                target = EditText(activity).apply {
                    showSoftInputOnFocus = false
                    isSingleLine = false
                    maxLines = 2
                }
                original = clipboard.primaryClip
                clipboard.setPrimaryClip(ClipData.newPlainText(name, source))
                copiedAt = requireNotNull(clipboard.primaryClipDescription).timestamp
                manager.onCreate()
                started = true
                panel = ClipboardHistoryView(activity, manager).apply {
                    onEditPanelVisibilityChanged = { editStates.add(it) }
                }
                activity.setContentView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(target)
                    addView(panel)
                })
                target.requestFocus()
                panel.setInputConnection(requireNotNull(target.onCreateInputConnection(EditorInfo())))
            }
            openDetail(source, pinned = false)
            tap(R.string.clipboard_pin)
            openDetail(source, pinned = true)
            val scrollBounds = Rect()
            var id = 0L
            scenario.onActivity {
                val entry = manager.getHistoryEntries().single()
                id = entry.id
                assertTrue(entry.isPinned)
                assertFalse(entry.isSensitive)
                assertTrue("Long press pasted into the editor", target.text.isEmpty())
                val scroll = panel.allViews.filterIsInstance<ScrollView>().single { it.isShown }
                assertTrue("Detail truncated the original text", (scroll.getChildAt(0) as TextView).text.toString() == source)
                assertTrue(scroll.canScrollVertically(1))
                assertTrue(scroll.getGlobalVisibleRect(scrollBounds))
            }
            val x = scrollBounds.centerX()
            val inset = scrollBounds.height() / 6
            assertTrue(device.swipe(x, scrollBounds.bottom - inset, x, scrollBounds.top + inset, 18))
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                val scroll = panel.allViews.filterIsInstance<ScrollView>().single { it.isShown }
                assertTrue("Detail did not scroll", scroll.scrollY > 0)
            }
            tap(R.string.clipboard_entry_edit_action)
            scenario.onActivity {
                assertTrue(panel.isEditInputActive())
                val field = panel.allViews.filterIsInstance<EditText>().single { it.isShown }
                assertTrue("Editor truncated the original text", field.text.toString() == source)
                val input = requireNotNull(panel.createEditInputConnection())
                assertTrue(input.commitText(suffix, 1))
                assertTrue("Edit was not inserted at the end", field.text.toString() == edited)
            }
            tap(R.string.clipboard_entry_edit_save)
            val saved = card(edited, pinned = true)
            scenario.onActivity {
                val entry = manager.getHistoryEntries().single()
                assertEquals(id, entry.id)
                assertTrue(entry.isPinned)
                assertTrue("Saved entry did not retain the edit", entry.text == edited)
                assertTrue("Editing changed the host editor", target.text.isEmpty())
                assertEquals(listOf(true, false), editStates)
                assertFalse(panel.isEditPanelShowing())
                assertSystemCopyUnchanged()
            }
            saved.click()
            instrumentation.waitForIdleSync()
            scenario.onActivity { assertTrue("Tap did not paste the edited entry", target.text.toString() == edited) }
            openDetail(edited, pinned = true)
            tap(R.string.clipboard_unpin)
            openDetail(edited, pinned = false)
            tap(R.string.clipboard_delete)
            val empty = panel.context.getString(R.string.clipboard_empty_state)
            assertTrue(device.wait(Until.hasObject(By.text(empty)), 8_000))
            scenario.onActivity {
                assertTrue(manager.getHistoryEntries().isEmpty())
                assertSystemCopyUnchanged()
                clipboard.setPrimaryClip(ClipData.newPlainText(name, "editable"))
            }
            openDetail("editable", pinned = false)
            tap(R.string.clipboard_entry_edit_action)
            scenario.onActivity {
                val field = panel.allViews.filterIsInstance<EditText>().single { it.isShown }
                val input = requireNotNull(panel.createEditInputConnection())
                assertTrue(input.performContextMenuAction(android.R.id.paste))
                assertEquals("editableeditable", field.text.toString())
                clipboard.setPrimaryClip(ClipData.newPlainText(name, "041257").apply {
                    description.extras = android.os.PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                })
                copiedAt = requireNotNull(clipboard.primaryClipDescription).timestamp
                assertTrue(input.performContextMenuAction(android.R.id.paste))
                assertTrue(field.onTextContextMenuItem(android.R.id.pasteAsPlainText))
                assertTrue(panel.handleEditKeyDown(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V), true))
                assertTrue("Sensitive paste entered history editor", field.text.toString() == "editableeditable")
            }
        } finally {
            scenario.onActivity {
                if (started) manager.onDestroy()
                val current = clipboard.primaryClipDescription
                if (copiedAt > 0 && current?.timestamp == copiedAt && current.label == name) {
                    original?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
                }
            }
            scenario.close()
            worker.shutdown()
            check(worker.awaitTermination(10, TimeUnit.SECONDS))
            instrumentation.waitForIdleSync()
            database.close()
            context.deleteDatabase(name)
            preferences.forEach(context::deleteSharedPreferences)
        }
    }
}
