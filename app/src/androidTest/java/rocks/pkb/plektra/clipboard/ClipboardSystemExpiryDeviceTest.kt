package rocks.pkb.plektra.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.view.KeyEvent
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import rocks.pkb.plektra.SettingsActivity
import rocks.pkb.plektra.SettingsManager

@RunWith(AndroidJUnit4::class)
class ClipboardSystemExpiryDeviceTest {
    @Test
    fun ctrlVPastesBeforeExpiryButCannotPasteTheExpiredOtp() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "clipboard-expiry-${UUID.randomUUID()}"
        val preferences = ConcurrentHashMap.newKeySet<String>()
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(key: String, mode: Int): SharedPreferences {
                val unique = "$name-$key"
                preferences.add(unique)
                return super.getSharedPreferences(unique, mode)
            }
        }
        SettingsManager.setClipboardHistoryEnabled(isolated, true)
        SettingsManager.setSensitiveClipboardRetentionTime(isolated, 30)
        val worker = Executors.newSingleThreadExecutor()
        val db = ClipboardDatabase(isolated, name)
        val main = Handler(Looper.getMainLooper())
        // Exercise the real scheduled cleanup without making the device wait a whole minute.
        val clock = { System.currentTimeMillis() + 55_000L }
        val history = ClipboardHistory(ClipboardDao(db), worker, { main.post(it) }, clock)
        val manager = ClipboardHistoryManager(isolated, { true }, history, clock)
        val code = "058261"
        val loaded = CountDownLatch(1)
        val expired = CountDownLatch(1)
        history.addListener { snapshot ->
            if (snapshot.entries.any { it.text == code && it.isOtp }) loaded.countDown()
            else if (loaded.count == 0L && snapshot.loadState == ClipboardHistory.LoadState.READY) expired.countDown()
        }
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val scenario = ActivityScenario.launch(SettingsActivity::class.java)
        lateinit var editor: EditText
        var original: ClipData? = null
        var copiedAt = 0L
        var started = false
        try {
            scenario.onActivity { activity ->
                editor = EditText(activity).apply { showSoftInputOnFocus = false }
                activity.setContentView(editor)
                assertTrue(editor.requestFocus())
                original = clipboard.primaryClip
                clipboard.setPrimaryClip(ClipData.newPlainText(name, code).apply {
                    description.extras = PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                })
                copiedAt = requireNotNull(clipboard.primaryClipDescription).timestamp
                manager.onCreate()
                started = true
            }
            assertTrue("The system code was not captured", loaded.await(10, TimeUnit.SECONDS))
            scenario.onActivity {
                val entry = manager.getHistoryEntries().single { it.isOtp }
                assertTrue(manager.expiresAt(entry) == copiedAt + 60_000L)
                editor.ctrlV()
                assertTrue("Ctrl+V did not paste the test code", editor.text.toString() == code)
                editor.setText("")
            }
            assertTrue("History timer did not expire", expired.await(15, TimeUnit.SECONDS))
            scenario.onActivity {
                assertTrue(editor.hasWindowFocus())
                editor.ctrlV()
                assertTrue("Ctrl+V still inserted text after expiry", editor.text.isEmpty())
                assertFalse("System copy survived expiry", clipboard.hasPrimaryClip())
            }
        } finally {
            scenario.onActivity {
                if (started) manager.onDestroy()
                val current = clipboard.primaryClipDescription
                if (copiedAt > 0 && (current == null || (current.timestamp == copiedAt && current.label == name))) {
                    original?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
                }
            }
            scenario.close()
            worker.shutdown()
            check(worker.awaitTermination(10, TimeUnit.SECONDS))
            instrumentation.waitForIdleSync()
            db.close()
            context.deleteDatabase(name)
            preferences.forEach(context::deleteSharedPreferences)
        }
    }

    private fun EditText.ctrlV() {
        val now = SystemClock.uptimeMillis()
        dispatchKeyShortcutEvent(
            KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, 0, KeyEvent.META_CTRL_ON)
        )
    }
}
