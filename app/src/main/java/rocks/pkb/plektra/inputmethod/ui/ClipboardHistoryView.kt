package rocks.pkb.plektra.inputmethod.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.Rect
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import rocks.pkb.plektra.R
import rocks.pkb.plektra.clipboard.ClipboardHistoryEntry
import rocks.pkb.plektra.clipboard.ClipboardHistoryManager
import rocks.pkb.plektra.inputmethod.KeyboardMotionPolicy

/**
 * Lightweight clipboard history UI that runs inside the SYM layout page.
 * Header + RecyclerView so we keep the fixed height + scrollable behavior.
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
    private var activeContextMenu: PopupMenu? = null
    var beforePaste: (() -> Unit)? = null
    private var currentInputConnection: InputConnection? = null
    private val entryHeightPx: Int
    private var pendingPinChange: Pair<Long, Boolean>? = null
    private val historyChangeListener: () -> Unit = { if (isAttachedToWindow) refresh() }
    private val accessStateListener: (Boolean) -> Unit = {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            refresh()
        } else {
            post { refresh() }
        }
    }
    var themeOverride: KeyboardThemeColors? = null
        set(value) {
            if (field == value) {
                return
            }
            field = value
            applyTheme()
        }

        init {
        // Use FrameLayout for two-level layout: header on top, scrollable content below
        setBackgroundColor(Color.TRANSPARENT)
        
        // Fixed height for the entire view - anchored to bottom above LEDs
        val fixedHeight = dpToPx(177f)
        setPadding(0, 0, 0, 0)
        entryHeightPx = dpToPx(64f)

        val smallPadding = dpToPx(8f)

        // Compact left-aligned heading with subtle divider line and 48 dp Clear action
        val header = KeyboardSurfaceHeading(context, context.getString(R.string.clipboard_history_title)).apply {
            layoutParams = FrameLayout.LayoutParams(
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
            rocks.pkb.plektra.ui.theme.PlektraFonts.apply(this, rocks.pkb.plektra.ui.theme.PlektraFonts.Weight.MEDIUM)
            isClickable = true
            isFocusable = true
            val padding = dpToPx(8f)
            setPadding(padding, padding / 2, padding, padding / 2)
            setOnClickListener {
                clipboardHistoryManager.clearHistory()
                refresh()
            }
        }
        header.action = clearButton
        addView(header)

        // Scrollable content container below the header (margin set after header is measured)
        val scrollContainer = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                gravity = Gravity.BOTTOM
            }
        }

        emptyStateView = TextView(context).apply {
            rocks.pkb.plektra.ui.theme.PlektraFonts.apply(this)
            text = context.getString(R.string.clipboard_empty_state)
            textSize = 14f
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        recyclerView = RecyclerView(context).apply {
            layoutManager = GridLayoutManager(context, 3, RecyclerView.VERTICAL, false)
            adapter = this@ClipboardHistoryView.adapter
            clipToPadding = false  // Important: allows scrolling into padding area
            setHasFixedSize(false)
            // Keep only the clearance needed by the overlaid close control.
            setPadding(smallPadding, smallPadding, smallPadding, dpToPx(32f) + smallPadding)
            isNestedScrollingEnabled = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        defaultItemAnimator = recyclerView.itemAnimator
        KeyboardMotionPolicy.configureRecyclerView(
            recyclerView = recyclerView,
            context = context,
            normalOverScrollMode = View.OVER_SCROLL_ALWAYS,
            defaultItemAnimator = defaultItemAnimator
        )

        // Spacing between items (no outer left/right padding)
        val spanCount = 3
        val spacingPx = dpToPx(4f)
        recyclerView.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                val pos = parent.getChildAdapterPosition(view)
                if (pos == RecyclerView.NO_POSITION) return

                val column = pos % spanCount

                // Inner spacing only, no outer edge padding
                outRect.left = if (column == 0) 0 else spacingPx / 2
                outRect.right = if (column == spanCount - 1) 0 else spacingPx / 2
                outRect.top = spacingPx / 2
                outRect.bottom = spacingPx / 2
                
                // No special handling for last row - padding is handled by RecyclerView padding
            }
        })

        scrollContainer.addView(emptyStateView)
        scrollContainer.addView(recyclerView)
        addView(scrollContainer)
        addView(createCloseButton())

        // After layout, place the scroll container below the real header height
        header.post {
            val lp = scrollContainer.layoutParams as? FrameLayout.LayoutParams ?: return@post
            lp.topMargin = header.height
            scrollContainer.layoutParams = lp
            scrollContainer.requestLayout()
        }
        
        // Set fixed height for the entire view to anchor it above LEDs
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            fixedHeight
        )

        applyTheme()
        refresh()
    }

    fun setInputConnection(connection: InputConnection?) {
        currentInputConnection = connection
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        clipboardHistoryManager.addAccessStateListener(accessStateListener)
        clipboardHistoryManager.addHistoryChangeListener(historyChangeListener)
        clipboardHistoryManager.onHistoryOpened()
        refresh()
    }

    override fun onDetachedFromWindow() {
        clipboardHistoryManager.removeAccessStateListener(accessStateListener)
        clipboardHistoryManager.removeHistoryChangeListener(historyChangeListener)
        activeContextMenu?.dismiss()
        activeContextMenu = null
        pendingPinChange = null
        super.onDetachedFromWindow()
    }

    fun useHostCloseControl() {
        closeButton?.visibility = View.GONE
    }

    fun configureSoftwareKeyboardMode(heightPx: Int?) {
        val targetHeight = heightPx?.takeIf { it > 0 } ?: dpToPx(177f)
        updateHeight(targetHeight)
    }

    private fun updateHeight(heightPx: Int) {
        (layoutParams ?: ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heightPx)).also {
            it.height = heightPx
            layoutParams = it
        }
    }

    fun refresh() {
        val state = clipboardHistoryManager.uiState()
        if (state.status != ClipboardHistoryManager.Status.READY) {
            activeContextMenu?.dismiss()
            activeContextMenu = null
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
        recyclerView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        clearButton.visibility = View.VISIBLE
        emptyStateView.text = context.getString(R.string.clipboard_empty_state)
        
        // Save current scroll position before updating the list
        val layoutManager = recyclerView.layoutManager as? GridLayoutManager
        val firstVisiblePosition = layoutManager?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        val firstVisibleView = layoutManager?.findViewByPosition(firstVisiblePosition)
        val offset = firstVisibleView?.let { 
            it.top - recyclerView.paddingTop 
        } ?: 0
        
        adapter.submitList(entries) {
            // Recalculate item decorations so spacing is correct after insertions
            recyclerView.invalidateItemDecorations()
            val requestedPin = pendingPinChange
            val pinApplied = requestedPin != null && entries.any {
                it.id == requestedPin.first && it.isPinned == requestedPin.second
            }
            if (requestedPin != null && (pinApplied || entries.none { it.id == requestedPin.first && !it.isSensitive })) {
                pendingPinChange = null
            }
            if (pinApplied) {
                recyclerView.post {
                    recyclerView.scrollToPosition(0)
                }
            } else if (firstVisiblePosition != RecyclerView.NO_POSITION && firstVisiblePosition < entries.size) {
                // Restore scroll position after list update to prevent unwanted scrolling
                recyclerView.post {
                    layoutManager?.scrollToPositionWithOffset(firstVisiblePosition, offset)
                }
            }
        }
        val hasEntries = entries.isNotEmpty()
        emptyStateView.visibility = if (hasEntries) View.GONE else View.VISIBLE
        recyclerView.visibility = if (hasEntries) View.VISIBLE else View.GONE
        clearButton.isEnabled = hasEntries
    }

    private fun createCloseButton(): View {
        val width = dpToPx(36f)
        val height = dpToPx(32f)
        val padding = dpToPx(4f)
        return ImageView(context).apply {
            setImageResource(R.drawable.ic_close_24)
            contentDescription = context.getString(R.string.close)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(padding, padding, padding, padding)
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(width, height).apply {
                gravity = Gravity.BOTTOM or Gravity.END
            }
            setOnClickListener {
                onCloseRequested?.invoke()
            }
            closeButton = this
            applyCloseButtonTheme(this)
        }
    }

    private fun createCloseButtonBackground(): GradientDrawable {
        val theme = themeOverride
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(theme?.statusBarButton ?: Color.argb(95, 220, 38, 38))
            cornerRadius = chromeRadius(dpToPx(32f))
        }
    }

    private fun showClipboardContextMenu(view: View, entry: ClipboardHistoryEntry) {
        if (!clipboardHistoryManager.isHistoryAccessible()) return
        activeContextMenu?.dismiss()
        val menu = PopupMenu(context, view)
        activeContextMenu = menu
        val pinText = context.getString(R.string.clipboard_pin)
        val unpinText = context.getString(R.string.clipboard_unpin)
        val deleteText = context.getString(R.string.clipboard_delete)

        if (!entry.isSensitive) {
            menu.menu.add(if (entry.isPinned) unpinText else pinText)
        }
        menu.menu.add(deleteText)

        menu.setOnMenuItemClickListener { item ->
            if (!clipboardHistoryManager.isHistoryAccessible()) {
                activeContextMenu = null
                return@setOnMenuItemClickListener true
            }
            when (item.title.toString()) {
                pinText, unpinText -> {
                    // The list refreshes when the change has been stored.
                    pendingPinChange = entry.id to !entry.isPinned
                    clipboardHistoryManager.toggleClipPinned(entry.id)
                    true
                }
                deleteText -> {
                    clipboardHistoryManager.removeEntry(entry.id, force = true)
                    true
                }
                else -> false
            }
        }
        menu.setOnDismissListener { activeContextMenu = null }
        menu.show()
    }

    private fun onEntryClicked(entry: ClipboardHistoryEntry) {
        beforePaste?.invoke()
        clipboardHistoryManager.pasteEntry(entry.id, currentInputConnection)
    }

    private fun createRoundedBackground(isPinned: Boolean = false): GradientDrawable {
        val theme = themeOverride
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            val color = if (theme != null) {
                if (isPinned) blendColors(theme.normalKey, theme.accent, 0.28f) else theme.normalKey
            } else if (isPinned) {
                Color.argb(60, 7, 7, 212)
            } else {
                Color.argb(40, 255, 255, 255)
            }
            setColor(color)
            if (theme != null && isPinned) {
                setStroke(dpToPx(1f), theme.accent)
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
        adapter.notifyDataSetChanged()
    }

    private fun applyCloseButtonTheme(button: ImageView) {
        val theme = themeOverride
        button.setColorFilter(theme?.textAndIcons ?: Color.WHITE)
        button.background = createCloseButtonBackground()
    }

    private fun colorWithAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private fun dpToPx(dp: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp,
            context.resources.displayMetrics
        ).toInt()
    }

    private inner class ClipboardHistoryViewHolder(
        itemView: View,
        val textView: TextView
    ) : RecyclerView.ViewHolder(itemView)

    private inner class ClipboardHistoryAdapter :
        ListAdapter<ClipboardHistoryEntry, ClipboardHistoryViewHolder>(DiffCallback) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ClipboardHistoryViewHolder {
            val container = FrameLayout(context).apply {
                // Default background, will be updated in onBindViewHolder based on isPinned
                background = createRoundedBackground(false)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    entryHeightPx
                )
                val padding = dpToPx(12f)
                setPadding(padding, padding, padding, padding)
                isClickable = true
                isFocusable = true
                isLongClickable = true
            }

            val textView = TextView(context).apply {
                rocks.pkb.plektra.ui.theme.PlektraFonts.apply(this)
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                textSize = 14f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(themeOverride?.textAndIcons ?: Color.WHITE)
            }

            container.addView(textView)

            return ClipboardHistoryViewHolder(container, textView)
        }

        override fun onBindViewHolder(holder: ClipboardHistoryViewHolder, position: Int) {
            val entry = getItem(position)
            if (!clipboardHistoryManager.isHistoryAccessible()) {
                holder.textView.text = ""
                holder.itemView.contentDescription = null
                holder.itemView.isClickable = false
                holder.itemView.isLongClickable = false
                holder.itemView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                holder.itemView.setOnClickListener(null)
                holder.itemView.setOnLongClickListener(null)
                return
            }
            val preview = if (entry.isSensitive) context.getString(R.string.clipboard_sensitive_preview) else entry.text
            holder.textView.text = preview
            holder.itemView.contentDescription = preview
            holder.itemView.isClickable = true
            holder.itemView.isLongClickable = true
            holder.itemView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            
            // Update background color based on pinned status
            holder.itemView.background = createRoundedBackground(entry.isPinned)

            holder.itemView.setOnClickListener {
                onEntryClicked(entry)
            }

            holder.itemView.setOnLongClickListener { view ->
                showClipboardContextMenu(view, entry)
                true
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<ClipboardHistoryEntry>() {
        override fun areItemsTheSame(oldItem: ClipboardHistoryEntry, newItem: ClipboardHistoryEntry): Boolean {
            return oldItem.id == newItem.id
        }

        override fun areContentsTheSame(oldItem: ClipboardHistoryEntry, newItem: ClipboardHistoryEntry): Boolean {
            return oldItem.timeStamp == newItem.timeStamp &&
                oldItem.isPinned == newItem.isPinned &&
                oldItem.text == newItem.text && oldItem.isSensitive == newItem.isSensitive
        }
    }
}
