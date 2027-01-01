package rocks.pkb.plektra.clipboard

import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.share.ShareClipboardCache
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * Connects the Android clipboard and the history UI to [ClipboardHistory].
 * Reads are pure functions of the latest published snapshot, the device lock state and the
 * current time; changes carry the displayed entry, which the history validates again
 * when it executes them.
 */
class ClipboardHistoryManager internal constructor(
    private val context: Context,
    private val accessPolicy: ClipboardHistoryAccessPolicy,
    private val history: ClipboardHistory,
    private val clock: () -> Long = System::currentTimeMillis
) : ClipboardManager.OnPrimaryClipChangedListener {

    constructor(context: Context) : this(
        context,
        SystemClipboardHistoryAccessPolicy(context),
        ClipboardHistory.getInstance(context)
    )

    /** What the history UI may show right now. */
    enum class Status { LOCKED, LOADING, ERROR, READY }

    data class UiState(val status: Status, val entries: List<ClipboardHistoryEntry>)

    private val privateState by lazy { context.getSharedPreferences("clipboard_history_state", Context.MODE_PRIVATE) }
    private lateinit var clipboardManager: ClipboardManager
    private var isEnabled: Boolean = true // TODO: Add setting
    private var deviceStateReceiverRegistered = false
    private var screenOffReceived = false
    private var lastHistoryAccessible: Boolean? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val removalListener = ::clearMatchingSystemCopy
    private val expiryCleanup = Runnable { history.purgeExpired(retention(), republish = true) }
    private val historyChangeListeners = linkedSetOf<() -> Unit>()
    private val snapshotListener: (ClipboardHistory.Snapshot) -> Unit = { snapshot ->
        scheduleExpiryCleanup(snapshot.nextExpiry)
        historyChangeListeners.toList().forEach { it() }
    }

    private val failureListener: (ClipboardHistory.Operation) -> Unit = { operation ->
        when (operation) {
            ClipboardHistory.Operation.EDIT -> showError(R.string.clipboard_entry_edit_failed)
            ClipboardHistory.Operation.SAVE -> showError(R.string.clipboard_save_failed)
            ClipboardHistory.Operation.PIN -> showError(R.string.clipboard_pin_failed)
            ClipboardHistory.Operation.DELETE -> showError(R.string.clipboard_delete_failed)
            ClipboardHistory.Operation.CLEAR -> showError(R.string.clipboard_clear_failed)
            // Background cleanup is retried by the expiry timer; a toast would only repeat.
            ClipboardHistory.Operation.CLEANUP -> Unit
        }
    }
    private var errorToast: Toast? = null

    // SharedPreferences holds listeners weakly, so this one stays a field.
    private val retentionListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (SettingsManager.isClipboardRetentionKey(key)) reapplyRetention()
    }

    private val accessStateListeners = linkedSetOf<(Boolean) -> Unit>()
    private val deviceStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_TIME_CHANGED) {
                // The expiry timer counts uptime; a wall-clock jump moves the actual expiry times.
                reapplyRetention()
                return
            }
            screenOffReceived = intent?.action == Intent.ACTION_SCREEN_OFF
            if (!screenOffReceived && history.snapshot.nextExpiry <= clock()) reapplyRetention()
            refreshAccessState()
        }
    }

    fun onCreate() {
        clipboardManager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboardManager.addPrimaryClipChangedListener(this)
        history.addListener(snapshotListener)
        history.addRemovalListener(removalListener)
        history.addFailureListener(failureListener)
        SettingsManager.getPreferences(context).registerOnSharedPreferenceChangeListener(retentionListener)
        registerDeviceStateReceiver()
        lastHistoryAccessible = isHistoryAccessible()

        // Check if history is enabled
        isEnabled = getClipboardHistoryEnabled()

        // Queued first, so copies captured below wait for the load.
        history.start(retention())
        // An already loaded history publishes nothing on start; this schedules expiry for this manager.
        reapplyRetention()
        if (isEnabled) {
            refreshAccessState()
            fetchPrimaryClip()
        }
    }

    fun onDestroy() {
        clipboardManager.removePrimaryClipChangedListener(this)
        if (deviceStateReceiverRegistered) {
            runCatching { context.unregisterReceiver(deviceStateReceiver) }
            deviceStateReceiverRegistered = false
        }
        history.removeListener(snapshotListener)
        history.removeRemovalListener(removalListener)
        history.removeFailureListener(failureListener)
        SettingsManager.getPreferences(context).unregisterOnSharedPreferenceChangeListener(retentionListener)
        mainHandler.removeCallbacks(expiryCleanup)
        errorToast?.cancel()
        errorToast = null
        accessStateListeners.clear()
        historyChangeListeners.clear()
    }

    override fun onPrimaryClipChanged() {
        releaseReplacedShareCopies()
        if (!isEnabled || !isHistoryAccessible()) return
        fetchPrimaryClip()
    }

    /** Files the share target placed on the clipboard are only kept while they are the current clip. */
    private fun releaseReplacedShareCopies() {
        if (!ShareClipboardCache.hasCopies(context)) return
        val clipboard = clipboardManager
        thread(name = "share-clipboard-prune") {
            // A null clip is unknown (no access, locked device): then only expired copies go.
            runCatching { ShareClipboardCache.prune(context) { clipboard.primaryClip } }
        }
    }

    /**
     * A clip that can't be read (the app that copied it denies its content, or the clipboard
     * service fails) is skipped and logged: this runs for every copy, in the keyboard's process.
     */
    private fun fetchPrimaryClip() {
        try {
            readPrimaryClip()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Skipped a clip that couldn't be read (${e.javaClass.simpleName})")
        }
    }

    private fun readPrimaryClip() {
        if (!isHistoryAccessible()) return
        val clipData = clipboardManager.primaryClip ?: return
        val sensitive = clipData.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true
        if (clipData.itemCount == 0 || clipData.description?.hasMimeType("text/*") == false) {
            return
        }

        clipData.getItemAt(0)?.let { clipItem ->
            val timeStamp = clipData.description.timestamp.takeIf { it > 0 } ?: clock()
            if (timeStamp == privateState.getLong(LAST_SENSITIVE_COPY, -1)) return
            val content = clipItem.coerceToText(context)
            if (TextUtils.isEmpty(content)) return
            if (!isHistoryAccessible()) return

            history.addClip(content.toString(), timeStamp, sensitive, retention()) {
                // Remember only the timestamp, on the FIFO worker after storage. Neither
                // expiry nor deleting an older row can re-import the same system copy.
                privateState.edit().putLong(LAST_SENSITIVE_COPY, timeStamp).commit()
            }
        }
    }

    /**
     * Called whenever a history view opens: retries a failed load and removes expired entries.
     */
    fun onHistoryOpened() {
        val retention = retention()
        history.start(retention)
        history.purgeExpired(retention)
    }

    fun uiState(): UiState {
        if (!isHistoryAccessible()) return UiState(Status.LOCKED, emptyList())
        val snapshot = history.snapshot
        return when (snapshot.loadState) {
            ClipboardHistory.LoadState.LOADING -> UiState(Status.LOADING, emptyList())
            ClipboardHistory.LoadState.ERROR -> UiState(Status.ERROR, emptyList())
            ClipboardHistory.LoadState.READY -> {
                // Expiry is enforced here too, so a pending cleanup never exposes an expired clip.
                val retention = retention()
                val now = clock()
                UiState(Status.READY, snapshot.entries.filterNot { retention.isExpired(it, now) })
            }
        }
    }

    fun getHistoryEntries(): List<ClipboardHistoryEntry> = uiState().entries

    fun getHistorySize(): Int = getHistoryEntries().size

    fun getHistoryEntryContent(id: Long): ClipboardHistoryEntry? = getHistoryEntries().firstOrNull { it.id == id }

    fun toggleClipPinned(entry: ClipboardHistoryEntry) {
        if (entry.isSensitive || getHistoryEntryContent(entry.id) != entry) return
        history.togglePinned(entry, retention())
    }

    /** Use one checked snapshot. A second framework paste could read a different, sensitive clip. */
    internal fun readPasteTextForEdit(): String? {
        if (!isEnabled || !isHistoryAccessible()) return null
        return try {
            val clip = clipboardManager.primaryClip ?: return null
            val description = clip.description
            if (clip.itemCount != 1 || !description.hasMimeType("text/*") || description.timestamp <= 0 ||
                description.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true ||
                description.timestamp == privateState.getLong(LAST_SENSITIVE_COPY, -1)) return null
            val item = clip.getItemAt(0)
            if (item.uri != null || item.intent != null) return null
            val text = item.text?.toString() ?: return null
            val snapshot = history.snapshot
            if (snapshot.loadState != ClipboardHistory.LoadState.READY ||
                snapshot.entries.any { it.isSensitive && it.text == text }) return null
            text.takeIf { isHistoryAccessible() }
        } catch (_: RuntimeException) {
            null
        }
    }

    fun editEntry(entry: ClipboardHistoryEntry, text: String) {
        if (entry.isSensitive || text.isEmpty() || getHistoryEntryContent(entry.id) != entry) return
        history.edit(entry, text, retention())
    }

    fun removeEntry(entry: ClipboardHistoryEntry, force: Boolean = false) {
        if ((entry.isPinned && !force) || getHistoryEntryContent(entry.id) != entry) return
        history.delete(entry, force, retention())
    }

    fun clearHistory() {
        val state = uiState()
        if (state.status != Status.READY) return
        history.clearNonPinned(state.entries, retention())
    }

    // When expiry happens behind the lock screen, keep only a transient fingerprint until
    // unlock. Never retain expired plaintext for a retry or write the fingerprint to disk.

    private fun fingerprint(text: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_16BE))

    private fun clearMatchingSystemCopy(removed: List<ClipboardHistoryEntry>) {
        if (!isEnabled) return
        if (!isHistoryAccessible()) {
            val last = privateState.getLong(LAST_SENSITIVE_COPY, -1)
            removed.singleOrNull { it.isSensitive && it.timeStamp == last }?.let {
                history.deferredClear = ClipboardHistory.DeferredClear(last, fingerprint(it.text))
            }
            return
        }
        clearIfCurrent { timestamp, text ->
            removed.any { it.timeStamp == timestamp && it.text == text }
        }
    }

    /**
     * Android may deny a read and offers no atomic compare-and-clear. Check the original
     * text and Android's copy timestamp together immediately before the separate clear.
     * Do not infer identity from a URI, coerced text, a partial multi-item clip or our clock.
     */
    private fun clearIfCurrent(matches: (Long, String) -> Boolean) {
        try {
            val clip = clipboardManager.primaryClip ?: return
            val timestamp = clip.description.timestamp
            if (timestamp <= 0 || clip.itemCount != 1 || !clip.description.hasMimeType("text/*")) return
            val item = clip.getItemAt(0)
            if (item.uri != null || item.intent != null) return
            val text = item.text?.toString() ?: return
            if (!matches(timestamp, text)) return
            if (clipboardManager.primaryClipDescription?.timestamp != timestamp) return
            clipboardManager.clearPrimaryClip()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Failed to clear system clipboard (${e.javaClass.simpleName})")
            showError(R.string.clipboard_system_clear_failed)
        }
    }

    fun expiresAt(entry: ClipboardHistoryEntry): Long = retention().expiresAt(entry)

    fun pasteEntry(entry: ClipboardHistoryEntry, inputConnection: InputConnection?) {
        if (inputConnection == null || getHistoryEntryContent(entry.id) != entry) return
        val deleteCode = entry.isPossibleCode && ClipboardPrivacyPreferences.isDeleteCodeAfterPaste(context)
        // A remote editor can acknowledge the IPC and still filter or truncate the edit.
        // Require the full code at the expected cursor position before deleting it.
        val before = if (deleteCode) inputConnection.cursorBeforePaste(0) else null
        if (getHistoryEntryContent(entry.id) != entry || !inputConnection.commitText(entry.text, 1)) return
        if (before == null) return
        val after = inputConnection.cursorBeforePaste(entry.text.length) ?: return
        if (after.position == before.position + entry.text.length && after.prefix == entry.text) {
            removeEntry(entry)
        }
    }

    private data class Cursor(val position: Int, val prefix: String)

    private fun InputConnection.cursorBeforePaste(length: Int): Cursor? {
        fun read(text: CharSequence, offset: Int, start: Int, end: Int): Cursor? {
            if (offset < 0 || start !in 0..text.length || end !in 0..text.length) return null
            val left = minOf(start, end)
            if (length > left || (length > 0 && start != end)) return null
            return Cursor(offset + left, text.subSequence(left - length, left).toString())
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val window = getSurroundingText(length, 0, 0)
                if (window != null && window.offset >= 0) {
                    return read(window.text, window.offset, window.selectionStart, window.selectionEnd)
                }
            }
            val window = getExtractedText(ExtractedTextRequest().apply {
                hintMaxChars = maxOf(length, 1)
                hintMaxLines = 1
            }, 0) ?: return null
            read(window.text ?: return null, window.startOffset, window.selectionStart, window.selectionEnd)
        } catch (_: RuntimeException) {
            null
        }
    }

    fun addHistoryChangeListener(listener: () -> Unit) { historyChangeListeners += listener }

    fun removeHistoryChangeListener(listener: () -> Unit) { historyChangeListeners -= listener }

    fun isHistoryAccessible(): Boolean = !screenOffReceived && accessPolicy.isHistoryAccessible()

    fun addAccessStateListener(listener: (Boolean) -> Unit) {
        accessStateListeners += listener
    }

    fun removeAccessStateListener(listener: (Boolean) -> Unit) {
        accessStateListeners -= listener
    }

    internal fun refreshAccessState() {
        val accessible = isHistoryAccessible()
        if (isEnabled && accessible) {
            history.deferredClear?.let { pending ->
                history.deferredClear = null
                clearIfCurrent { timestamp, text ->
                    timestamp == pending.timestamp && pending.fingerprint.contentEquals(fingerprint(text))
                }
            }
        }
        if (lastHistoryAccessible == accessible) return
        lastHistoryAccessible = accessible
        accessStateListeners.toList().forEach { listener -> listener(accessible) }
    }

    /**
     * Paste the given text into the input connection.
     */
    fun pasteText(text: String, inputConnection: InputConnection?) {
        if (!isHistoryAccessible()) return
        inputConnection?.commitText(text, 1)
    }

    /**
     * Shows the clipboard history popup above the keyboard.
     * Returns the popup view that was created.
     */
    fun showClipboardHistoryPopup(
        inputConnection: InputConnection?,
        onDismiss: () -> Unit
    ): ClipboardHistoryPopupView? {
        if (!isEnabled) return null

        return ClipboardHistoryPopupView(context, this).apply {
            setOnItemClickListener { entry ->
                pasteEntry(entry, inputConnection)
                dismiss()
                onDismiss()
            }
            setOnEditClickListener(::editEntry)
            setOnPinClickListener { entry ->
                toggleClipPinned(entry)
            }
            setOnDeleteClickListener { entry ->
                removeEntry(entry, force = true)
            }
            setOnClearAllClickListener {
                clearHistory()
            }
            show()
        }
    }

    /** Purges with the current retention and republishes, which reschedules the expiry timer. */
    private fun reapplyRetention() {
        history.purgeExpired(retention(), republish = true)
    }

    /** Replaces the visible error, so failures do not queue up. */
    private fun showError(@StringRes message: Int) {
        errorToast?.cancel()
        errorToast = Toast.makeText(context, message, Toast.LENGTH_SHORT).also { it.show() }
    }

    private fun scheduleExpiryCleanup(nextExpiry: Long) {
        mainHandler.removeCallbacks(expiryCleanup)
        if (nextExpiry == Long.MAX_VALUE) return
        mainHandler.postDelayed(expiryCleanup, (nextExpiry - clock()).coerceAtLeast(0L))
    }

    private fun retention() = ClipboardRetention.fromSettings(context)

    private fun getClipboardHistoryEnabled(): Boolean {
        return SettingsManager.getClipboardHistoryEnabled(context)
    }

    private fun registerDeviceStateReceiver() {
        if (deviceStateReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_USER_UNLOCKED)
            addAction(Intent.ACTION_TIME_CHANGED)
        }
        ContextCompat.registerReceiver(
            context,
            deviceStateReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        deviceStateReceiverRegistered = true
    }

    companion object {
        private const val LAST_SENSITIVE_COPY = "last_sensitive_copy"
        private const val TAG = "ClipboardHistoryManager"
    }
}
