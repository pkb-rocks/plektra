package rocks.pkb.plektra.inputmethod.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import rocks.pkb.plektra.R
import rocks.pkb.plektra.clipboard.ClipboardContrast
import rocks.pkb.plektra.clipboard.ClipboardHistoryEntry
import rocks.pkb.plektra.clipboard.ClipboardHistoryManager
import rocks.pkb.plektra.clipboard.ClipboardPrivacyUi
import rocks.pkb.plektra.clipboard.NormalDetailPalette
import rocks.pkb.plektra.clipboard.NormalEntryDetailOverlay
import rocks.pkb.plektra.clipboard.SensitiveCardPalette
import rocks.pkb.plektra.clipboard.SensitiveClipboardCardView
import rocks.pkb.plektra.clipboard.SensitiveClipboardSessionController
import rocks.pkb.plektra.inputmethod.KeyboardMotionPolicy
import rocks.pkb.plektra.ui.theme.PlektraFonts

/**
 * Clipboard history UI inside the SYM layout page.
 * Normal entries render in a scannable 2-column grid; sensitive entries span full width.
 * Long-pressing a normal entry opens an inline scrollable detail and edit overlay.
 */
class ClipboardHistoryView(
    context: Context,
    private val clipboardHistoryManager: ClipboardHistoryManager,
    private val onCloseRequested: (() -> Unit)? = null
) : FrameLayout(context) {

    private val adapter = ClipboardHistoryAdapter()
    private val recyclerView: RecyclerView
    private val defaultItemAnimator: RecyclerView.ItemAnimator?
    private val emptyStateView: TextView
    private val clearButton: TextView
    private val titleText: TextView
    private lateinit var heading: KeyboardSurfaceHeading
    private var closeButton: ImageView? = null
    private val entryDetailOverlay: NormalEntryDetailOverlay
    var beforePaste: (() -> Unit)? = null
    var onEditPanelVisibilityChanged: ((Boolean) -> Unit)? = null
    private var currentInputConnection: InputConnection? = null
    private val entryHeightPx: Int
    private var pendingPinChange: Pair<Long, Boolean>? = null
    private var listenersRegistered = false
    private var reorderingContainer = false

    private val privacySession: SensitiveClipboardSessionController = SensitiveClipboardSessionController(
        context = context,
        manager = clipboardHistoryManager,
        isActive = { isAttachedToWindow && visibility == View.VISIBLE && windowVisibility == View.VISIBLE },
        currentEntries = { adapter.currentList },
        onUpdateSensitiveViews = { now, animateLock -> updateVisibleSensitiveHolders(now, animateLock) },
        onCancelActiveHolds = { cancelVisibleSensitiveHolds() },
        onRefreshNeeded = { refresh() },
        defaultAnchor = { this }
    )
    private val historyChangeListener: () -> Unit = { if (isAttachedToWindow) refresh() }
    private val accessStateListener: (Boolean) -> Unit = { accessible ->
        val action = {
            if (!accessible) {
                privacySession.onLockedOrInactive()
                entryDetailOverlay.dismiss()
            }
            refresh()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action() else post(action)
    }
    var themeOverride: KeyboardThemeColors? = null
        set(value) {
            if (field == value) return
            field = value
            applyTheme()
        }

    init {
        setBackgroundColor(Color.TRANSPARENT)

        val fixedHeight = dpToPx(177f)
        setPadding(0, 0, 0, 0)
        entryHeightPx = dpToPx(68f)
        val smallPadding = dpToPx(8f)

        val header = KeyboardSurfaceHeading(context, context.getString(R.string.clipboard_history_title)).apply {
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
            setPadding(dpToPx(12f), dpToPx(6f), dpToPx(12f), dpToPx(4f))
        }
        heading = header
        titleText = header.titleView

        clearButton = TextView(context).apply {
            text = context.getString(R.string.clipboard_clear_all)
            textSize = 13f
            PlektraFonts.apply(this, PlektraFonts.Weight.MEDIUM)
            isClickable = true
            isFocusable = true
            val padding = dpToPx(8f)
            setPadding(padding, padding / 2, padding, padding / 2)
            setOnClickListener {
                privacySession.clearReveal(animate = false)
                entryDetailOverlay.dismiss()
                clipboardHistoryManager.clearHistory()
                refresh()
            }
        }
        header.action = clearButton
        addView(header)

        val scrollContainer = FrameLayout(context).apply {
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                gravity = Gravity.BOTTOM
            }
        }

        emptyStateView = TextView(context).apply {
            PlektraFonts.apply(this)
            text = context.getString(R.string.clipboard_empty_state)
            textSize = 14f
            gravity = Gravity.CENTER
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val gridLayoutManager = GridLayoutManager(context, SPAN_COUNT, RecyclerView.VERTICAL, false).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int =
                    if (adapter.isSensitiveAt(position)) SPAN_COUNT else 1
            }
        }

        recyclerView = RecyclerView(context).apply {
            layoutManager = gridLayoutManager
            adapter = this@ClipboardHistoryView.adapter
            clipToPadding = false
            setHasFixedSize(false)
            setPadding(smallPadding, smallPadding, smallPadding, dpToPx(32f) + smallPadding)
            isNestedScrollingEnabled = true
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    if (newState != RecyclerView.SCROLL_STATE_IDLE) {
                        privacySession.clearReveal(animate = false)
                    }
                }
            })
        }
        defaultItemAnimator = recyclerView.itemAnimator
        KeyboardMotionPolicy.configureRecyclerView(
            recyclerView = recyclerView,
            context = context,
            normalOverScrollMode = View.OVER_SCROLL_ALWAYS,
            defaultItemAnimator = defaultItemAnimator
        )

        val spacingPx = dpToPx(6f)
        recyclerView.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                val pos = parent.getChildAdapterPosition(view)
                if (pos == RecyclerView.NO_POSITION) return
                val lp = view.layoutParams as? GridLayoutManager.LayoutParams
                val spanIndex = lp?.spanIndex ?: (pos % SPAN_COUNT)
                val spanSize = lp?.spanSize ?: 1
                outRect.left = if (spanIndex == 0) 0 else spacingPx / 2
                outRect.right = if (spanIndex + spanSize >= SPAN_COUNT) 0 else spacingPx / 2
                outRect.top = spacingPx / 2
                outRect.bottom = spacingPx / 2
            }
        })

        scrollContainer.addView(emptyStateView)
        scrollContainer.addView(recyclerView)
        addView(scrollContainer)
        addView(createCloseButton())

        entryDetailOverlay = NormalEntryDetailOverlay(
            context = context,
            accessible = clipboardHistoryManager::isHistoryAccessible,
            usesExternalImeHost = { onEditPanelVisibilityChanged != null },
            readPasteText = clipboardHistoryManager::readPasteTextForEdit,
            onEditModeChanged = { visible -> onEditPanelVisibilityChanged?.invoke(visible) },
            onSaveEdit = { entry, updatedText ->
                clipboardHistoryManager.editEntry(entry, updatedText)
            },
            onTogglePin = { entry ->
                pendingPinChange = entry.id to !entry.isPinned
                clipboardHistoryManager.toggleClipPinned(entry)
            },
            onDelete = { entry ->
                clipboardHistoryManager.removeEntry(entry, force = true)
            },
            onDismissed = { updateBackgroundContentAccessibility() }
        ).apply {
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        addView(entryDetailOverlay)

        header.post {
            val lp = scrollContainer.layoutParams as? LayoutParams ?: return@post
            lp.topMargin = header.height
            scrollContainer.layoutParams = lp
            scrollContainer.requestLayout()
        }

        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, fixedHeight)
        applyTheme()
        refresh()
    }

    fun setInputConnection(connection: InputConnection?) {
        currentInputConnection = connection
    }

    fun reorderingWithinContainer(block: () -> Unit) {
        reorderingContainer = true
        try {
            block()
        } finally {
            reorderingContainer = false
        }
    }

    fun isEditPanelShowing(): Boolean = entryDetailOverlay.isEditing

    internal val editor get() = entryDetailOverlay.editor

    fun isEditInputActive() = editor.active

    fun handleEditKeyDown(event: KeyEvent, ctrlActive: Boolean = event.isCtrlPressed) =
        editor.keyDown(event, ctrlActive)

    fun createEditInputConnection(): InputConnection? = editor.connection()

    fun closeEntryOverlay() {
        entryDetailOverlay.dismiss()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!listenersRegistered) {
            clipboardHistoryManager.addAccessStateListener(accessStateListener)
            clipboardHistoryManager.addHistoryChangeListener(historyChangeListener)
            privacySession.registerPreferences()
            listenersRegistered = true
        }
        clipboardHistoryManager.onHistoryOpened()
        refresh()
    }

    override fun onDetachedFromWindow() {
        privacySession.onLockedOrInactive()
        if (!reorderingContainer) {
            entryDetailOverlay.dismiss()
        }
        if (listenersRegistered) {
            clipboardHistoryManager.removeAccessStateListener(accessStateListener)
            clipboardHistoryManager.removeHistoryChangeListener(historyChangeListener)
            privacySession.unregisterPreferences()
            listenersRegistered = false
        }
        pendingPinChange = null
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        privacySession.onWindowFocusChanged(hasWindowFocus)
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != View.VISIBLE) {
            privacySession.onLockedOrInactive()
        } else if (isAttachedToWindow) {
            privacySession.scheduleCountdown()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != View.VISIBLE) {
            privacySession.onLockedOrInactive()
        } else if (isAttachedToWindow) {
            privacySession.scheduleCountdown()
        }
    }

    fun useHostCloseControl() {
        closeButton?.visibility = View.GONE
    }

    fun configureSoftwareKeyboardMode(heightPx: Int?) {
        val targetHeight = heightPx?.takeIf { it > 0 } ?: dpToPx(177f)
        (layoutParams ?: ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, targetHeight)).also {
            it.height = targetHeight
            layoutParams = it
        }
    }

    fun refresh() {
        privacySession.refreshMaskPreference()
        val state = clipboardHistoryManager.uiState()
        if (state.status != ClipboardHistoryManager.Status.READY) {
            privacySession.onLockedOrInactive()
            entryDetailOverlay.dismiss()
            adapter.submitList(emptyList())
            recyclerView.visibility = View.GONE
            recyclerView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            clearButton.visibility = View.GONE
            clearButton.isEnabled = false
            emptyStateView.text = context.getString(
                when (state.status) {
                    ClipboardHistoryManager.Status.LOADING -> R.string.clipboard_loading_state
                    ClipboardHistoryManager.Status.ERROR -> R.string.clipboard_error_state
                    else -> R.string.clipboard_locked_state
                }
            )
            emptyStateView.visibility = View.VISIBLE
            return
        }

        val entries = state.entries
        if (entries != adapter.currentList) {
            privacySession.clearReveal(updateViews = true, animate = false)
        }
        entryDetailOverlay.syncWithEntries(entries)
        updateBackgroundContentAccessibility()
        clearButton.visibility = View.VISIBLE
        emptyStateView.text = context.getString(R.string.clipboard_empty_state)

        val layoutManager = recyclerView.layoutManager as? GridLayoutManager
        val firstVisiblePosition = layoutManager?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        val firstVisibleView = layoutManager?.findViewByPosition(firstVisiblePosition)
        val offset = firstVisibleView?.let { it.top - recyclerView.paddingTop } ?: 0

        adapter.submitList(entries) {
            recyclerView.invalidateItemDecorations()
            val requestedPin = pendingPinChange
            val pinApplied = requestedPin != null && entries.any {
                it.id == requestedPin.first && it.isPinned == requestedPin.second
            }
            if (requestedPin != null && (pinApplied || entries.none { it.id == requestedPin.first && !it.isSensitive })) {
                pendingPinChange = null
            }
            if (pinApplied) {
                recyclerView.post { recyclerView.scrollToPosition(0) }
            } else if (firstVisiblePosition != RecyclerView.NO_POSITION && firstVisiblePosition < entries.size) {
                recyclerView.post { layoutManager?.scrollToPositionWithOffset(firstVisiblePosition, offset) }
            }
            updateVisibleSensitiveHolders(System.currentTimeMillis(), animateLock = false)
        }
        val hasEntries = entries.isNotEmpty()
        emptyStateView.visibility = if (hasEntries) View.GONE else View.VISIBLE
        recyclerView.visibility = if (hasEntries) View.VISIBLE else View.GONE
        clearButton.isEnabled = hasEntries
        privacySession.syncWithEntries(entries)
    }

    private fun updateBackgroundContentAccessibility() {
        val blocked = entryDetailOverlay.isShowing || !clipboardHistoryManager.isHistoryAccessible()
        val mode = if (blocked) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        recyclerView.importantForAccessibility = mode
        heading.importantForAccessibility = if (blocked) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun updateVisibleSensitiveHolders(now: Long, animateLock: Boolean) {
        val palette = sensitivePalette()
        for (i in 0 until recyclerView.childCount) {
            val child = recyclerView.getChildAt(i) ?: continue
            val holder = recyclerView.getChildViewHolder(child) as? SensitiveViewHolder ?: continue
            holder.card.updateDynamicState(palette, clipboardHistoryManager, privacySession, now, animateLock)
        }
    }

    private fun cancelVisibleSensitiveHolds() {
        for (i in 0 until recyclerView.childCount) {
            val child = recyclerView.getChildAt(i) ?: continue
            val holder = recyclerView.getChildViewHolder(child) as? SensitiveViewHolder ?: continue
            holder.card.cancelHoldControllers()
        }
    }

    private fun sensitivePalette(): SensitiveCardPalette {
        val theme = themeOverride
        val primary = theme?.textAndIcons ?: Color.WHITE
        val accent = theme?.accent ?: Color.parseColor("#6EA8FE")
        return SensitiveCardPalette(
            primaryText = primary,
            secondaryText = colorWithAlpha(primary, 178),
            accent = accent,
            codeRetentionText = colorWithAlpha(accent, 225),
            cardFillMasked = if (theme != null) blendColors(theme.normalKey, theme.specialKey, 0.45f)
                else Color.argb(56, 255, 255, 255),
            cardFillRevealed = if (theme != null) blendColors(theme.normalKey, theme.accent, 0.14f)
                else Color.argb(72, 110, 168, 254),
            cardStrokeMasked = colorWithAlpha(theme?.divider ?: Color.WHITE, if (theme != null) 210 else 64),
            badgeFill = colorWithAlpha(accent, 32),
            actionFillMasked = colorWithAlpha(primary, 22),
            actionFillRevealed = colorWithAlpha(accent, 36),
            revealIconTint = colorWithAlpha(primary, 215),
            deleteIconTint = colorWithAlpha(primary, 210),
            cardCornerRadiusPx = chromeRadius(dpToPx(72f)),
            actionCornerRadiusPx = chromeRadius(dpToPx(40f)),
            actionWidthPx = dpToPx(40f),
            actionHeightPx = dpToPx(44f),
            actionPaddingPx = dpToPx(10f),
            lockIconSizePx = dpToPx(13f)
        )
    }

    private fun normalDetailPalette(): NormalDetailPalette {
        val theme = themeOverride
        val primary = theme?.textAndIcons ?: Color.WHITE
        val accent = theme?.accent ?: Color.parseColor("#6EA8FE")
        val opaqueSurface = if (theme != null) ColorUtils.setAlphaComponent(theme.background, 255)
            else Color.parseColor("#181B20")
        val fieldBg = if (theme != null) ColorUtils.setAlphaComponent(theme.normalKey, 255)
            else Color.parseColor("#242830")
        val actionBg = if (theme != null) ColorUtils.setAlphaComponent(theme.specialKey, 255)
            else Color.parseColor("#2D323B")
        val border = theme?.divider ?: Color.parseColor("#3E4652")
        return NormalDetailPalette(
            surfaceBackground = opaqueSurface,
            fieldBackground = fieldBg,
            fieldBorder = border,
            primaryText = primary,
            secondaryText = colorWithAlpha(primary, 178),
            accent = accent,
            actionBackground = actionBg,
            cornerRadiusPx = chromeRadius(dpToPx(56f))
        )
    }

    private fun createCloseButton(): View {
        val padding = dpToPx(4f)
        return ImageView(context).apply {
            setImageResource(R.drawable.ic_close_24)
            contentDescription = context.getString(R.string.close)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(padding, padding, padding, padding)
            isClickable = true
            isFocusable = true
            layoutParams = LayoutParams(dpToPx(36f), dpToPx(32f)).apply {
                gravity = Gravity.BOTTOM or Gravity.END
            }
            setOnClickListener {
                privacySession.clearReveal(animate = false)
                entryDetailOverlay.dismiss()
                onCloseRequested?.invoke()
            }
            closeButton = this
            applyCloseButtonTheme(this)
        }
    }

    private fun openNormalEntryDetail(entry: ClipboardHistoryEntry) {
        if (!clipboardHistoryManager.isHistoryAccessible() || entry.isSensitive) return
        privacySession.clearReveal(animate = false)
        entryDetailOverlay.showDetail(entry, normalDetailPalette())
        updateBackgroundContentAccessibility()
    }

    private fun onEntryClicked(entry: ClipboardHistoryEntry) {
        privacySession.clearReveal(animate = false)
        beforePaste?.invoke()
        clipboardHistoryManager.pasteEntry(entry, currentInputConnection)
    }

    private fun createRoundedBackground(isPinned: Boolean = false): GradientDrawable {
        val theme = themeOverride
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            val color = when {
                theme != null && isPinned -> blendColors(theme.normalKey, theme.accent, 0.20f)
                theme != null -> theme.normalKey
                isPinned -> Color.argb(60, 7, 7, 212)
                else -> Color.argb(40, 255, 255, 255)
            }
            setColor(color)
            when {
                theme != null && isPinned -> setStroke(dpToPx(1f), theme.accent)
                theme != null -> setStroke(dpToPx(1f), colorWithAlpha(theme.divider, 140))
            }
            cornerRadius = chromeRadius(entryHeightPx)
        }
    }

    private fun chromeRadius(heightPx: Int): Float {
        val ratio = themeOverride?.chromeCornerRadiusRatio ?: 0.12f
        return (heightPx * ratio).coerceIn(dpToPx(4f).toFloat(), dpToPx(12f).toFloat())
    }

    private fun blendColors(base: Int, overlay: Int, amount: Float): Int {
        val inv = 1f - amount
        return Color.rgb(
            (Color.red(base) * inv + Color.red(overlay) * amount).toInt(),
            (Color.green(base) * inv + Color.green(overlay) * amount).toInt(),
            (Color.blue(base) * inv + Color.blue(overlay) * amount).toInt()
        )
    }

    internal fun refreshMotionPolicy() {
        KeyboardMotionPolicy.configureRecyclerView(
            recyclerView = recyclerView,
            context = context,
            normalOverScrollMode = View.OVER_SCROLL_ALWAYS,
            defaultItemAnimator = defaultItemAnimator
        )
    }

    private fun applyTheme() {
        val theme = themeOverride
        val image = theme?.textures?.get("background")
        val background = if (image != null) Color.TRANSPARENT else theme?.background ?: Color.TRANSPARENT
        rocks.pkb.plektra.ThemeTextureBackground.set(this, theme?.background ?: Color.TRANSPARENT, image)
        recyclerView.setBackgroundColor(background)
        refreshMotionPolicy()
        heading.applyTheme(theme)
        titleText.setTextColor(colorWithAlpha(theme?.textAndIcons ?: Color.WHITE, 200))
        clearButton.setTextColor(theme?.accent ?: Color.parseColor("#FF6B6B"))
        emptyStateView.setTextColor(colorWithAlpha(theme?.textAndIcons ?: Color.WHITE, 128))
        closeButton?.let { applyCloseButtonTheme(it) }
        entryDetailOverlay.applyPalette(normalDetailPalette())
        privacySession.clearReveal(updateViews = false, animate = false)
        adapter.notifyDataSetChanged()
    }

    private fun applyCloseButtonTheme(button: ImageView) {
        val theme = themeOverride
        button.setColorFilter(theme?.textAndIcons ?: Color.WHITE)
        button.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(theme?.statusBarButton ?: Color.argb(95, 220, 38, 38))
            cornerRadius = chromeRadius(dpToPx(32f))
        }
    }

    private fun colorWithAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private fun dpToPx(dp: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, context.resources.displayMetrics).toInt()

    private class NormalViewHolder(
        itemView: View,
        val textView: TextView,
        val pinBadge: ImageView
    ) : RecyclerView.ViewHolder(itemView)

    private class SensitiveViewHolder(val card: SensitiveClipboardCardView) : RecyclerView.ViewHolder(card)

    private inner class ClipboardHistoryAdapter :
        ListAdapter<ClipboardHistoryEntry, RecyclerView.ViewHolder>(DiffCallback) {

        fun isSensitiveAt(position: Int): Boolean =
            position in 0 until itemCount && getItem(position).isSensitive

        override fun getItemViewType(position: Int): Int =
            if (getItem(position).isSensitive) VIEW_TYPE_SENSITIVE else VIEW_TYPE_NORMAL

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == VIEW_TYPE_SENSITIVE) {
                val card = SensitiveClipboardCardView(context).apply {
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                return SensitiveViewHolder(card)
            }
            val container = FrameLayout(context).apply {
                background = createRoundedBackground(false)
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, entryHeightPx)
                setPadding(dpToPx(10f), dpToPx(8f), dpToPx(10f), dpToPx(8f))
                isClickable = true
                isFocusable = true
                isLongClickable = true
            }
            val textView = TextView(context).apply {
                PlektraFonts.apply(this)
                layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                textSize = 13.5f
                setLineSpacing(0f, 1.08f)
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setTextColor(themeOverride?.textAndIcons ?: Color.WHITE)
            }
            val pinBadge = ImageView(context).apply {
                setImageResource(R.drawable.ic_clipboard_pin_24)
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                visibility = View.GONE
                val size = dpToPx(12f)
                layoutParams = LayoutParams(size, size, Gravity.TOP or Gravity.END)
            }
            container.addView(textView)
            container.addView(pinBadge)
            return NormalViewHolder(container, textView, pinBadge)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val entry = getItem(position)
            when (holder) {
                is NormalViewHolder -> bindNormal(holder, entry)
                is SensitiveViewHolder -> holder.card.bind(
                    entry = entry,
                    palette = sensitivePalette(),
                    manager = clipboardHistoryManager,
                    session = privacySession,
                    onPaste = ::onEntryClicked,
                    onDelete = { clipboardHistoryManager.removeEntry(it, force = true) }
                )
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            super.onViewRecycled(holder)
            when (holder) {
                is SensitiveViewHolder -> {
                    val wasHolding = holder.card.hasActiveHold()
                    val recycledEntry = holder.card.boundEntry
                    holder.card.clearForRecycleOrLock()
                    if (wasHolding || (recycledEntry != null && privacySession.matchesRevealed(recycledEntry))) {
                        privacySession.clearReveal(updateViews = false, animate = false)
                    }
                }
                is NormalViewHolder -> {
                    holder.textView.text = ""
                    holder.pinBadge.visibility = View.GONE
                    holder.itemView.contentDescription = null
                    holder.itemView.setOnClickListener(null)
                    holder.itemView.setOnLongClickListener(null)
                    ViewCompat.setAccessibilityDelegate(holder.itemView, null)
                }
            }
        }

        private fun bindNormal(holder: NormalViewHolder, entry: ClipboardHistoryEntry) {
            if (!clipboardHistoryManager.isHistoryAccessible()) {
                holder.textView.text = ""
                holder.pinBadge.visibility = View.GONE
                holder.itemView.contentDescription = null
                holder.itemView.isClickable = false
                holder.itemView.isLongClickable = false
                holder.itemView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                holder.itemView.setOnClickListener(null)
                holder.itemView.setOnLongClickListener(null)
                ViewCompat.setAccessibilityDelegate(holder.itemView, null)
                return
            }
            val primary = themeOverride?.textAndIcons ?: Color.WHITE
            val accent = themeOverride?.accent ?: Color.parseColor("#6EA8FE")
            val tileSurface = ClipboardContrast.opaqueSurface(
                when {
                    themeOverride != null && entry.isPinned -> blendColors(themeOverride!!.normalKey, themeOverride!!.accent, 0.20f)
                    themeOverride != null -> themeOverride!!.normalKey
                    else -> Color.parseColor("#2A2A2A")
                }
            )
            holder.textView.setTextColor(primary)
            holder.textView.text = entry.text
            holder.textView.setPaddingRelative(0, 0, if (entry.isPinned) dpToPx(16f) else 0, 0)
            holder.pinBadge.visibility = if (entry.isPinned) View.VISIBLE else View.GONE
            if (entry.isPinned) {
                holder.pinBadge.setColorFilter(ClipboardContrast.ensureReadableOn(accent, primary, tileSurface))
            }
            holder.itemView.contentDescription = if (entry.isPinned) {
                context.getString(R.string.clipboard_privacy_pinned_a11y, entry.text)
            } else {
                entry.text
            }
            holder.itemView.isClickable = true
            holder.itemView.isLongClickable = true
            holder.itemView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            holder.itemView.background = createRoundedBackground(entry.isPinned)
            ClipboardPrivacyUi.installNormalCardAccessibility(holder.itemView, context)
            holder.itemView.setOnClickListener { onEntryClicked(entry) }
            holder.itemView.setOnLongClickListener {
                openNormalEntryDetail(entry)
                true
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<ClipboardHistoryEntry>() {
        override fun areItemsTheSame(oldItem: ClipboardHistoryEntry, newItem: ClipboardHistoryEntry): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: ClipboardHistoryEntry, newItem: ClipboardHistoryEntry): Boolean =
            oldItem.timeStamp == newItem.timeStamp &&
                oldItem.isPinned == newItem.isPinned &&
                oldItem.text == newItem.text &&
                oldItem.isSensitive == newItem.isSensitive &&
                oldItem.isOtp == newItem.isOtp &&
                oldItem.isPossibleCode == newItem.isPossibleCode
    }

    companion object {
        private const val SPAN_COUNT = 2
        private const val VIEW_TYPE_NORMAL = 0
        private const val VIEW_TYPE_SENSITIVE = 1
    }
}
