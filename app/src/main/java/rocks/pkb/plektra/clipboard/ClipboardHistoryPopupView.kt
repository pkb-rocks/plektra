package rocks.pkb.plektra.clipboard

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import rocks.pkb.plektra.R
import rocks.pkb.plektra.inputmethod.KeyboardMotionPolicy
import rocks.pkb.plektra.ui.theme.PlektraFonts

/**
 * Popup window that displays clipboard history.
 * Triggered by SHIFT+CTRL+V keyboard shortcut.
 */
class ClipboardHistoryPopupView(
    private val context: Context,
    private val clipboardHistoryManager: ClipboardHistoryManager
) {

    private val popupWindow: PopupWindow
    private val contentView: LinearLayout
    private val listPanel: LinearLayout
    private val entriesContainer: LinearLayout
    private val clearButton: Button
    private val entryDetailOverlay: NormalEntryDetailOverlay
    private val sensitiveCards = mutableListOf<SensitiveClipboardCardView>()
    private val sensitivePalette = SensitiveCardPalette.popupDefault(context)
    private val detailPalette = NormalDetailPalette.popupDefault(context)
    private var currentEntries: List<ClipboardHistoryEntry> = emptyList()
    private var listenersRegistered = false

    private val privacySession: SensitiveClipboardSessionController = SensitiveClipboardSessionController(
        context = context,
        manager = clipboardHistoryManager,
        isActive = { popupWindow.isShowing },
        currentEntries = { currentEntries },
        onUpdateSensitiveViews = { now, animateLock -> updateSensitiveCards(now, animateLock) },
        onCancelActiveHolds = { sensitiveCards.forEach { it.cancelHoldControllers() } },
        onRefreshNeeded = { refreshEntries() },
        defaultAnchor = { contentView }
    )
    private val historyChangeListener: () -> Unit = { if (popupWindow.isShowing) refreshEntries() }
    private val accessStateListener: (Boolean) -> Unit = { accessible ->
        val action = {
            if (!accessible) {
                privacySession.onLockedOrInactive()
                entryDetailOverlay.dismiss()
            }
            refreshEntries()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action() else contentView.post(action)
    }

    private var onItemClickListener: ((ClipboardHistoryEntry) -> Unit)? = null
    private var onPinClickListener: ((ClipboardHistoryEntry) -> Unit)? = null
    private var onDeleteClickListener: ((ClipboardHistoryEntry) -> Unit)? = null
    private var onEditClickListener: ((ClipboardHistoryEntry, String) -> Unit)? = null
    private var onClearAllClickListener: (() -> Unit)? = null

    init {
        contentView = object : LinearLayout(context) {
            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                privacySession.onWindowFocusChanged(hasWindowFocus)
            }

            override fun onWindowVisibilityChanged(visibility: Int) {
                super.onWindowVisibilityChanged(visibility)
                if (visibility != View.VISIBLE) {
                    privacySession.onLockedOrInactive()
                } else if (popupWindow.isShowing) {
                    privacySession.scheduleCountdown()
                }
            }

            override fun onDetachedFromWindow() {
                privacySession.onLockedOrInactive()
                entryDetailOverlay.dismiss()
                super.onDetachedFromWindow()
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.parseColor("#1E1E1E"))
                setStroke(dpToPx(1f), Color.parseColor("#333333"))
                cornerRadius = dpToPx(12f).toFloat()
            }
            val padding = dpToPx(14f)
            setPadding(padding, padding, padding, padding)
        }

        val bodyHost = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        listPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dpToPx(8f) }
        }

        val titleText = TextView(context).apply {
            PlektraFonts.apply(this, PlektraFonts.Weight.SEMIBOLD)
            text = context.getString(R.string.clipboard_history_title)
            textSize = 17f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        clearButton = Button(context).apply {
            text = context.getString(R.string.clipboard_clear_all)
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#333333"))
            val buttonPadding = dpToPx(8f)
            setPadding(buttonPadding, buttonPadding / 2, buttonPadding, buttonPadding / 2)
            setOnClickListener {
                privacySession.clearReveal(animate = false)
                entryDetailOverlay.dismiss()
                if (clipboardHistoryManager.isHistoryAccessible()) {
                    onClearAllClickListener?.invoke()
                }
                refreshEntries()
            }
        }

        header.addView(titleText)
        header.addView(clearButton)
        listPanel.addView(header)

        entriesContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val scrollView = ScrollView(context).apply {
            addView(entriesContainer)
            setOnScrollChangeListener { _, _, _, _, _ -> privacySession.clearReveal(animate = false) }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpToPx(320f))
        }
        KeyboardMotionPolicy.configureScrollableView(scrollView, context)
        listPanel.addView(scrollView)

        entryDetailOverlay = NormalEntryDetailOverlay(
            context = context,
            accessible = clipboardHistoryManager::isHistoryAccessible,
            usesExternalImeHost = { false },
            readPasteText = clipboardHistoryManager::readPasteTextForEdit,
            onEditModeChanged = { editing ->
                if (popupWindow.isShowing) {
                    popupWindow.inputMethodMode = if (editing) PopupWindow.INPUT_METHOD_NEEDED
                        else PopupWindow.INPUT_METHOD_FROM_FOCUSABLE
                    popupWindow.update()
                }
            },
            onSaveEdit = { entry, updatedText ->
                onEditClickListener?.invoke(entry, updatedText)
                refreshEntries()
            },
            onTogglePin = { entry ->
                onPinClickListener?.invoke(entry)
                refreshEntries()
            },
            onDelete = { entry ->
                onDeleteClickListener?.invoke(entry)
                refreshEntries()
            },
            onDismissed = {
                listPanel.visibility = View.VISIBLE
            }
        ).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dpToPx(360f)
            )
        }

        bodyHost.addView(listPanel)
        bodyHost.addView(entryDetailOverlay)
        contentView.addView(bodyHost)

        val popupWidth = minOf(
            dpToPx(400f),
            (context.resources.displayMetrics.widthPixels * 0.92f).toInt().coerceAtLeast(dpToPx(280f))
        )

        popupWindow = PopupWindow(
            contentView,
            popupWidth,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            elevation = 8f
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            KeyboardMotionPolicy.configurePopupWindow(this, context)
            setOnDismissListener { cleanupOnClose() }
        }

        refreshEntries()
    }

    fun setOnItemClickListener(listener: (ClipboardHistoryEntry) -> Unit) {
        onItemClickListener = listener
    }

    fun setOnPinClickListener(listener: (ClipboardHistoryEntry) -> Unit) {
        onPinClickListener = listener
    }

    fun setOnDeleteClickListener(listener: (ClipboardHistoryEntry) -> Unit) {
        onDeleteClickListener = listener
    }

    fun setOnEditClickListener(listener: (ClipboardHistoryEntry, String) -> Unit) {
        onEditClickListener = listener
    }

    fun setOnClearAllClickListener(listener: () -> Unit) {
        onClearAllClickListener = listener
    }

    private fun refreshEntries() {
        privacySession.refreshMaskPreference()
        privacySession.clearReveal(updateViews = false, animate = false)
        sensitiveCards.forEach { it.clearForRecycleOrLock() }
        sensitiveCards.clear()
        entriesContainer.removeAllViews()

        val state = clipboardHistoryManager.uiState()
        clearButton.visibility = if (state.status == ClipboardHistoryManager.Status.READY) View.VISIBLE else View.GONE
        if (state.status != ClipboardHistoryManager.Status.READY) {
            privacySession.onLockedOrInactive()
            entryDetailOverlay.dismiss()
            currentEntries = emptyList()
            when (state.status) {
                ClipboardHistoryManager.Status.LOCKED -> addStateText(R.string.clipboard_locked_state)
                ClipboardHistoryManager.Status.LOADING -> addStateText(R.string.clipboard_loading_state)
                ClipboardHistoryManager.Status.ERROR -> addStateText(R.string.clipboard_error_state)
                else -> Unit
            }
            return
        }

        currentEntries = state.entries
        entryDetailOverlay.syncWithEntries(currentEntries)
        if (currentEntries.isEmpty()) {
            addStateText(R.string.clipboard_empty_state)
        } else {
            val now = System.currentTimeMillis()
            val pendingNormals = mutableListOf<ClipboardHistoryEntry>()
            fun flushNormalPair() {
                if (pendingNormals.isEmpty()) return
                entriesContainer.addView(
                    createNormalRow(
                        first = pendingNormals[0],
                        second = pendingNormals.getOrNull(1)
                    )
                )
                pendingNormals.clear()
            }
            currentEntries.forEach { entry ->
                if (entry.isSensitive) {
                    flushNormalPair()
                    entriesContainer.addView(createSensitiveEntryView(entry, now))
                } else {
                    pendingNormals += entry
                    if (pendingNormals.size == 2) {
                        flushNormalPair()
                    }
                }
            }
            flushNormalPair()
        }
        privacySession.syncWithEntries(currentEntries)
    }

    private fun addStateText(stringRes: Int) {
        val stateText = TextView(context).apply {
            PlektraFonts.apply(this)
            text = context.getString(stringRes)
            textSize = 14f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
            val padding = dpToPx(16f)
            setPadding(padding, padding, padding, padding)
        }
        entriesContainer.addView(stateText)
    }

    private fun createNormalRow(
        first: ClipboardHistoryEntry,
        second: ClipboardHistoryEntry?
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dpToPx(6f) }
        }
        val tileHeight = dpToPx(68f)
        row.addView(
            createNormalEntryView(first).apply {
                layoutParams = LinearLayout.LayoutParams(0, tileHeight, 1f)
            }
        )
        row.addView(
            Space(context).apply {
                layoutParams = LinearLayout.LayoutParams(dpToPx(6f), 0)
            }
        )
        if (second != null) {
            row.addView(
                createNormalEntryView(second).apply {
                    layoutParams = LinearLayout.LayoutParams(0, tileHeight, 1f)
                }
            )
        } else {
            row.addView(
                View(context).apply {
                    visibility = View.INVISIBLE
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    layoutParams = LinearLayout.LayoutParams(0, tileHeight, 1f)
                }
            )
        }
        return row
    }

    private fun createNormalEntryView(entry: ClipboardHistoryEntry): View {
        val container = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(if (entry.isPinned) Color.parseColor("#253042") else Color.parseColor("#2A2A2A"))
                setStroke(
                    dpToPx(1f),
                    if (entry.isPinned) Color.parseColor("#6EA8FE") else Color.parseColor("#3B424D")
                )
                cornerRadius = dpToPx(8f).toFloat()
            }
            setPadding(dpToPx(10f), dpToPx(8f), dpToPx(10f), dpToPx(8f))
            isClickable = true
            isFocusable = true
            isLongClickable = true
            contentDescription = if (entry.isPinned) {
                context.getString(R.string.clipboard_privacy_pinned_a11y, entry.text)
            } else {
                entry.text
            }
            ClipboardPrivacyUi.installNormalCardAccessibility(this, context)
            setOnClickListener {
                privacySession.clearReveal(animate = false)
                onItemClickListener?.invoke(entry)
            }
            setOnLongClickListener {
                openNormalEntryDetail(entry)
                true
            }
        }

        val textView = TextView(context).apply {
            PlektraFonts.apply(this)
            text = entry.text
            textSize = 13.5f
            setLineSpacing(0f, 1.08f)
            setTextColor(Color.WHITE)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPaddingRelative(0, 0, if (entry.isPinned) dpToPx(16f) else 0, 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        container.addView(textView)

        if (entry.isPinned) {
            val pinSize = dpToPx(12f)
            val pinBadge = ImageView(context).apply {
                setImageResource(R.drawable.ic_clipboard_pin_24)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setColorFilter(Color.parseColor("#6EA8FE"))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = FrameLayout.LayoutParams(pinSize, pinSize, Gravity.TOP or Gravity.END)
            }
            container.addView(pinBadge)
        }

        return container
    }

    private fun openNormalEntryDetail(entry: ClipboardHistoryEntry) {
        if (!clipboardHistoryManager.isHistoryAccessible() || entry.isSensitive) return
        privacySession.clearReveal(animate = false)
        listPanel.visibility = View.GONE
        entryDetailOverlay.showDetail(entry, detailPalette)
    }

    private fun createSensitiveEntryView(entry: ClipboardHistoryEntry, now: Long): View {
        val card = SensitiveClipboardCardView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dpToPx(6f) }
        }
        card.bind(
            entry = entry,
            palette = sensitivePalette,
            manager = clipboardHistoryManager,
            session = privacySession,
            onPaste = { onItemClickListener?.invoke(it) },
            onDelete = {
                onDeleteClickListener?.invoke(it)
                refreshEntries()
            },
            now = now
        )
        sensitiveCards += card
        return card
    }

    private fun updateSensitiveCards(now: Long, animateLock: Boolean) {
        sensitiveCards.forEach { card ->
            card.updateDynamicState(sensitivePalette, clipboardHistoryManager, privacySession, now, animateLock)
        }
    }

    private fun registerListeners() {
        if (listenersRegistered) return
        clipboardHistoryManager.addAccessStateListener(accessStateListener)
        clipboardHistoryManager.addHistoryChangeListener(historyChangeListener)
        privacySession.registerPreferences()
        listenersRegistered = true
    }

    private fun cleanupOnClose() {
        privacySession.onLockedOrInactive()
        entryDetailOverlay.dismiss()
        sensitiveCards.forEach { it.cancelHoldControllers() }
        if (listenersRegistered) {
            clipboardHistoryManager.removeAccessStateListener(accessStateListener)
            clipboardHistoryManager.removeHistoryChangeListener(historyChangeListener)
            privacySession.unregisterPreferences()
            listenersRegistered = false
        }
    }

    fun show() {
        registerListeners()
        clipboardHistoryManager.onHistoryOpened()
        refreshEntries()
        popupWindow.showAtLocation(contentView, Gravity.CENTER, 0, 0)
        privacySession.scheduleCountdown(currentEntries)
    }

    fun dismiss() {
        cleanupOnClose()
        popupWindow.dismiss()
    }

    private fun dpToPx(dp: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, context.resources.displayMetrics).toInt()
}
