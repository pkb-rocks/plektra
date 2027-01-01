package rocks.pkb.plektra.clipboard

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateFormat
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import rocks.pkb.plektra.inputmethod.PanelEditText
import rocks.pkb.plektra.inputmethod.PanelEditor
import androidx.core.graphics.ColorUtils
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.inputmethod.KeyboardMotionPolicy
import rocks.pkb.plektra.ui.theme.PlektraFonts
import java.util.Date
import kotlin.math.hypot

/**
 * Shared preference keys and accessors for sensitive clipboard UI options.
 */
internal object ClipboardPrivacyPreferences {
    const val KEY_FULLY_MASK_SENSITIVE = "clipboard_fully_mask_sensitive"
    const val KEY_DELETE_CODE_AFTER_PASTE = "clipboard_delete_code_after_paste"

    fun isFullyMaskSensitive(context: Context): Boolean =
        SettingsManager.getPreferences(context).getBoolean(KEY_FULLY_MASK_SENSITIVE, false)

    fun setFullyMaskSensitive(context: Context, enabled: Boolean) {
        SettingsManager.getPreferences(context).edit().putBoolean(KEY_FULLY_MASK_SENSITIVE, enabled).apply()
    }

    fun isDeleteCodeAfterPaste(context: Context): Boolean =
        SettingsManager.getPreferences(context).getBoolean(KEY_DELETE_CODE_AFTER_PASTE, false)

    fun setDeleteCodeAfterPaste(context: Context, enabled: Boolean) {
        SettingsManager.getPreferences(context).edit().putBoolean(KEY_DELETE_CODE_AFTER_PASTE, enabled).apply()
    }
}

internal data class SensitiveCardPalette(
    val primaryText: Int,
    val secondaryText: Int,
    val accent: Int,
    val codeRetentionText: Int,
    val cardFillMasked: Int,
    val cardFillRevealed: Int,
    val cardStrokeMasked: Int,
    val badgeFill: Int,
    val actionFillMasked: Int,
    val actionFillRevealed: Int,
    val revealIconTint: Int,
    val deleteIconTint: Int,
    val cardCornerRadiusPx: Float,
    val actionCornerRadiusPx: Float,
    val actionWidthPx: Int,
    val actionHeightPx: Int,
    val actionPaddingPx: Int,
    val lockIconSizePx: Int
) {
    companion object {
        fun popupDefault(context: Context): SensitiveCardPalette {
            val dm = context.resources.displayMetrics
            fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, dm).toInt()
            val accent = Color.parseColor("#6EA8FE")
            val radius = dp(8f).toFloat()
            return SensitiveCardPalette(
                primaryText = Color.WHITE,
                secondaryText = Color.parseColor("#B8C0CC"),
                accent = accent,
                codeRetentionText = Color.parseColor("#9CC2FF"),
                cardFillMasked = Color.parseColor("#262A30"),
                cardFillRevealed = Color.parseColor("#223042"),
                cardStrokeMasked = Color.parseColor("#3E4652"),
                badgeFill = Color.argb(48, 110, 168, 254),
                actionFillMasked = Color.argb(26, 255, 255, 255),
                actionFillRevealed = Color.argb(60, 110, 168, 254),
                revealIconTint = Color.parseColor("#D8DEE9"),
                deleteIconTint = Color.parseColor("#D0D5DD"),
                cardCornerRadiusPx = radius,
                actionCornerRadiusPx = radius,
                actionWidthPx = dp(44f),
                actionHeightPx = dp(44f),
                actionPaddingPx = dp(11f),
                lockIconSizePx = dp(14f)
            )
        }
    }
}

internal data class NormalDetailPalette(
    val surfaceBackground: Int,
    val fieldBackground: Int,
    val fieldBorder: Int,
    val primaryText: Int,
    val secondaryText: Int,
    val accent: Int,
    val actionBackground: Int,
    val cornerRadiusPx: Float
) {
    companion object {
        fun popupDefault(context: Context): NormalDetailPalette {
            val dm = context.resources.displayMetrics
            fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, dm).toInt()
            return NormalDetailPalette(
                surfaceBackground = Color.parseColor("#1E1E1E"),
                fieldBackground = Color.parseColor("#282C34"),
                fieldBorder = Color.parseColor("#444C58"),
                primaryText = Color.WHITE,
                secondaryText = Color.parseColor("#B8C0CC"),
                accent = Color.parseColor("#6EA8FE"),
                actionBackground = Color.parseColor("#2D323B"),
                cornerRadiusPx = dp(8f).toFloat()
            )
        }
    }
}

internal object ClipboardContrast {
    const val MIN_CONTRAST_AA = 4.5
    private val REVEAL_BLUES = intArrayOf(
        Color.parseColor("#60A5FA"),
        Color.parseColor("#1D4ED8"),
        Color.parseColor("#93C5FD"),
        Color.parseColor("#BFDBFE"),
        Color.parseColor("#1E40AF")
    )

    fun opaqueSurface(surface: Int): Int =
        if (Color.alpha(surface) == 255) surface else ColorUtils.compositeColors(surface, Color.BLACK)

    fun ensureReadableOn(
        preferred: Int,
        fallback: Int,
        opaqueSurface: Int,
        minContrast: Double = MIN_CONTRAST_AA
    ): Int {
        val effective = ColorUtils.compositeColors(preferred, opaqueSurface)
        return if (ColorUtils.calculateContrast(effective, opaqueSurface) >= minContrast) preferred else fallback
    }

    fun resolveRevealBlue(opaqueSurface: Int, fallback: Int): Int {
        var bestColor = fallback
        var bestContrast = 0.0
        for (blue in REVEAL_BLUES) {
            val contrast = ColorUtils.calculateContrast(blue, opaqueSurface)
            if (contrast >= MIN_CONTRAST_AA) return blue
            if (contrast > bestContrast) {
                bestContrast = contrast
                bestColor = blue
            }
        }
        return if (bestContrast >= MIN_CONTRAST_AA) bestColor else fallback
    }

    fun textColorOnFill(fill: Int): Int {
        val opaque = opaqueSurface(fill)
        val whiteContrast = ColorUtils.calculateContrast(Color.WHITE, opaque)
        val darkText = Color.parseColor("#111111")
        val darkContrast = ColorUtils.calculateContrast(darkText, opaque)
        return if (whiteContrast >= darkContrast) Color.WHITE else darkText
    }
}

/**
 * Shared sensitive clipboard entry card used by both [ClipboardHistoryPopupView]
 * and `inputmethod.ui.ClipboardHistoryView`.
 */
internal class SensitiveClipboardCardView(context: Context) : LinearLayout(context) {
    private val contentArea: LinearLayout
    private val lockIcon: ImageView
    private val badgeView: TextView
    private val copyTimeView: TextView
    private val previewView: TextView
    private val retentionView: TextView
    private val revealButton: ImageView
    private val deleteButton: ImageView

    var boundEntry: ClipboardHistoryEntry? = null
        private set

    private var cardHoldController: ClipboardPrivacyUi.HoldToRevealController? = null
    private var revealHoldController: ClipboardPrivacyUi.HoldToRevealController? = null
    private var toggleRevealCallback: ((ClipboardHistoryEntry, View) -> Unit)? = null
    private var deleteCallback: ((ClipboardHistoryEntry) -> Unit)? = null
    private var lastLockEntryId: Long? = null
    private var lastLockOpenState: Boolean? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(72f)
        setPadding(dp(10f), dp(8f), dp(8f), dp(8f))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO

        contentArea = LinearLayout(context).apply {
            orientation = VERTICAL
            isClickable = true
            isFocusable = true
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val metaRow = MetaRowLayout(context, lockGap = dp(5f), timeGap = dp(6f), rowGap = dp(2f)).apply {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        lockIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_clipboard_lock_24)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = ViewGroup.LayoutParams(dp(13f), dp(13f))
        }
        badgeView = TextView(context).apply {
            PlektraFonts.apply(this, PlektraFonts.Weight.MEDIUM)
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        copyTimeView = TextView(context).apply {
            PlektraFonts.apply(this)
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        metaRow.setChildren(lockIcon, badgeView, copyTimeView)

        previewView = TextView(context).apply {
            PlektraFonts.apply(this, PlektraFonts.Weight.MEDIUM)
            textSize = 14.5f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3f)
            }
        }
        retentionView = TextView(context).apply {
            PlektraFonts.apply(this)
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2f)
            }
        }
        contentArea.addView(metaRow)
        contentArea.addView(previewView)
        contentArea.addView(retentionView)

        val actionsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6f)
            }
        }
        revealButton = createActionIcon(R.drawable.ic_clipboard_visibility_24, R.string.clipboard_privacy_reveal_button_desc)
        deleteButton = createActionIcon(R.drawable.delete_24, R.string.clipboard_privacy_delete_button_desc)
        actionsRow.addView(revealButton)
        actionsRow.addView(deleteButton)

        addView(contentArea)
        addView(actionsRow)
    }

    private fun createActionIcon(drawableRes: Int, contentDescRes: Int) = ImageView(context).apply {
        setImageResource(drawableRes)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(contentDescRes)
    }

    @SuppressLint("ClickableViewAccessibility")
    fun bind(
        entry: ClipboardHistoryEntry,
        palette: SensitiveCardPalette,
        manager: ClipboardHistoryManager,
        session: SensitiveClipboardSessionController,
        onPaste: (ClipboardHistoryEntry) -> Unit,
        onDelete: (ClipboardHistoryEntry) -> Unit,
        now: Long = System.currentTimeMillis()
    ) {
        val previousEntry = boundEntry
        val hadActiveHold = hasActiveHold()
        cancelHoldControllers()
        resetLockAnimation()
        if (hadActiveHold || (previousEntry != null && session.matchesRevealed(previousEntry))) {
            session.clearReveal(updateViews = false, animate = false)
        }
        if (!manager.isHistoryAccessible()) {
            clearForRecycleOrLock()
            return
        }

        boundEntry = entry
        lastLockEntryId = entry.id
        lastLockOpenState = null
        toggleRevealCallback = { target, anchor -> session.toggleAccessibilityReveal(target, anchor) }
        deleteCallback = { target ->
            session.clearReveal(animate = false)
            onDelete(target)
        }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setInteractive(true)

        cardHoldController = ClipboardPrivacyUi.HoldToRevealController(
            view = contentArea,
            immediate = false,
            isAccessible = { session.isEntryLiveAndFocused(entry) },
            shouldReveal = { session.canReveal(entry) },
            onHoldStart = { session.startHoldReveal(entry) },
            onHoldEnd = { session.endHoldReveal(entry.id) }
        ).also { contentArea.setOnTouchListener(it) }
        contentArea.setOnClickListener {
            session.clearReveal(animate = false)
            onPaste(entry)
        }

        revealHoldController = ClipboardPrivacyUi.HoldToRevealController(
            view = revealButton,
            immediate = true,
            isAccessible = { session.canReveal(entry) },
            onHoldStart = { session.startHoldReveal(entry) },
            onHoldEnd = { session.endHoldReveal(entry.id) }
        ).also { revealButton.setOnTouchListener(it) }
        revealButton.setOnClickListener { session.toggleAccessibilityReveal(entry, revealButton) }
        deleteButton.setOnClickListener { deleteCallback?.invoke(entry) }

        updateDynamicState(palette, manager, session, now, animateLock = false)
    }

    @SuppressLint("ClickableViewAccessibility")
    fun updateDynamicState(
        palette: SensitiveCardPalette,
        manager: ClipboardHistoryManager,
        session: SensitiveClipboardSessionController,
        now: Long = System.currentTimeMillis(),
        animateLock: Boolean = false
    ) {
        val entry = boundEntry ?: return
        if (!manager.isHistoryAccessible()) {
            clearForRecycleOrLock()
            return
        }

        val fullyMasked = session.fullyMaskSensitive
        val visibleOtp = entry.isOtp && !fullyMasked
        val revealed = !visibleOtp && session.isRevealed(entry)
        val lockOpen = visibleOtp || revealed
        val expiresAt = manager.expiresAt(entry)
        val cardFill = if (revealed) palette.cardFillRevealed else palette.cardFillMasked
        val cardSurface = ClipboardContrast.opaqueSurface(cardFill)
        val secondaryColor = ClipboardContrast.ensureReadableOn(palette.secondaryText, palette.primaryText, cardSurface)

        background = roundedRect(
            fill = cardFill,
            cornerRadiusPx = palette.cardCornerRadiusPx,
            strokePx = dp(if (revealed) 1.5f else 1f),
            strokeColor = if (revealed) ClipboardContrast.resolveRevealBlue(cardSurface, palette.accent) else palette.cardStrokeMasked
        )

        lockIcon.layoutParams?.let { lp ->
            if (lp.width != palette.lockIconSizePx || lp.height != palette.lockIconSizePx) {
                lp.width = palette.lockIconSizePx
                lp.height = palette.lockIconSizePx
                lockIcon.layoutParams = lp
            }
        }
        val lockColor = when {
            revealed -> ClipboardContrast.resolveRevealBlue(cardSurface, palette.primaryText)
            visibleOtp || entry.isOtp || entry.isPossibleCode ->
                ClipboardContrast.ensureReadableOn(palette.accent, palette.primaryText, cardSurface)
            else -> secondaryColor
        }
        applyLockIconState(entry.id, lockOpen, lockColor, animate = animateLock && !visibleOtp)

        badgeView.text = ClipboardPrivacyUi.badgeLabel(context, entry)
        if (entry.isOtp || entry.isPossibleCode) {
            val badgeSurface = ColorUtils.compositeColors(palette.badgeFill, cardSurface)
            badgeView.setTextColor(ClipboardContrast.ensureReadableOn(palette.accent, palette.primaryText, badgeSurface))
            badgeView.background = roundedRect(palette.badgeFill, dp(999f).toFloat())
            badgeView.setPadding(dp(6f), dp(1f), dp(6f), dp(1f))
        } else {
            badgeView.setTextColor(secondaryColor)
            badgeView.background = null
            badgeView.setPadding(0, 0, 0, 0)
        }

        copyTimeView.text = ClipboardPrivacyUi.formatCopyTime(context, entry.timeStamp)
        copyTimeView.setTextColor(secondaryColor)

        previewView.text = if (revealed) entry.text else entry.maskedPreview(fullyMasked)
        previewView.setTextColor(palette.primaryText)
        previewView.letterSpacing = if (visibleOtp) 0.08f else 0f

        val isCode = entry.isOtp || entry.isPossibleCode
        retentionView.text = ClipboardPrivacyUi.formatRetention(
            context, expiresAt, spoken = false, now = now
        )
        retentionView.setTextColor(
            if (isCode) ClipboardContrast.ensureReadableOn(palette.codeRetentionText, secondaryColor, cardSurface)
            else secondaryColor
        )

        contentArea.contentDescription = ClipboardPrivacyUi.buildSensitiveContentDescription(
            context, entry, revealed, fullyMasked, expiresAt, now
        )
        ClipboardPrivacyUi.installSensitiveCardAccessibility(
            view = contentArea,
            context = context,
            canToggleReveal = !visibleOtp,
            revealed = revealed,
            onToggleReveal = { toggleRevealCallback?.invoke(entry, contentArea) },
            onDelete = { deleteCallback?.invoke(entry) }
        )

        if (visibleOtp) {
            revealButton.visibility = View.GONE
        } else {
            revealButton.visibility = View.VISIBLE
            val revealFill = if (revealed) palette.actionFillRevealed else palette.actionFillMasked
            val revealSurface = ColorUtils.compositeColors(revealFill, cardSurface)
            applyActionGeometry(revealButton, palette, marginStartPx = 0)
            revealButton.setImageResource(
                if (revealed) R.drawable.ic_clipboard_visibility_off_24 else R.drawable.ic_clipboard_visibility_24
            )
            revealButton.setColorFilter(
                ClipboardContrast.ensureReadableOn(
                    if (revealed) ClipboardContrast.resolveRevealBlue(revealSurface, palette.primaryText)
                    else palette.revealIconTint,
                    palette.primaryText,
                    revealSurface
                )
            )
            revealButton.background = roundedRect(revealFill, palette.actionCornerRadiusPx)
            revealButton.contentDescription = context.getString(
                if (revealed) R.string.clipboard_privacy_hide_button_desc else R.string.clipboard_privacy_reveal_button_desc
            )
        }

        val deleteSurface = ColorUtils.compositeColors(palette.actionFillMasked, cardSurface)
        applyActionGeometry(deleteButton, palette, marginStartPx = if (visibleOtp) 0 else dp(4f))
        deleteButton.setColorFilter(
            ClipboardContrast.ensureReadableOn(palette.deleteIconTint, palette.primaryText, deleteSurface)
        )
        deleteButton.background = roundedRect(palette.actionFillMasked, palette.actionCornerRadiusPx)
    }

    private fun applyLockIconState(entryId: Long, open: Boolean, color: Int, animate: Boolean) {
        val stateChanged = lastLockEntryId == entryId && lastLockOpenState != null && lastLockOpenState != open
        lastLockEntryId = entryId
        lastLockOpenState = open

        lockIcon.setImageResource(if (open) R.drawable.ic_clipboard_lock_open_24 else R.drawable.ic_clipboard_lock_24)
        lockIcon.setColorFilter(color)

        if (!stateChanged || !animate || !KeyboardMotionPolicy.animationsEnabled(context)) {
            resetLockAnimation()
            return
        }
        lockIcon.animate().cancel()
        if (open) {
            lockIcon.scaleX = 0.84f
            lockIcon.scaleY = 0.84f
            lockIcon.rotation = -14f
            lockIcon.translationY = dp(1.5f).toFloat()
            lockIcon.animate()
                .scaleX(1f)
                .scaleY(1f)
                .rotation(0f)
                .translationY(0f)
                .setDuration(LOCK_OPEN_ANIM_MS)
                .start()
        } else {
            lockIcon.scaleX = 1.08f
            lockIcon.scaleY = 1.08f
            lockIcon.rotation = 8f
            lockIcon.translationY = 0f
            lockIcon.animate()
                .scaleX(1f)
                .scaleY(1f)
                .rotation(0f)
                .setDuration(LOCK_CLOSE_ANIM_MS)
                .start()
        }
    }

    private fun resetLockAnimation() {
        lockIcon.animate().cancel()
        lockIcon.scaleX = 1f
        lockIcon.scaleY = 1f
        lockIcon.rotation = 0f
        lockIcon.translationY = 0f
    }

    fun hasActiveHold(): Boolean =
        cardHoldController?.isHoldingOrPending == true || revealHoldController?.isHoldingOrPending == true

    fun cancelHoldControllers() {
        cardHoldController?.abort(notifyEnd = false)
        revealHoldController?.abort(notifyEnd = false)
    }

    fun clearForRecycleOrLock() {
        cancelHoldControllers()
        resetLockAnimation()
        cardHoldController = null
        revealHoldController = null
        boundEntry = null
        lastLockEntryId = null
        lastLockOpenState = null
        toggleRevealCallback = null
        deleteCallback = null
        previewView.text = ""
        badgeView.text = ""
        copyTimeView.text = ""
        retentionView.text = ""
        contentArea.contentDescription = null
        contentArea.setOnTouchListener(null)
        contentArea.setOnClickListener(null)
        ViewCompat.setAccessibilityDelegate(contentArea, null)
        revealButton.setOnTouchListener(null)
        revealButton.setOnClickListener(null)
        deleteButton.setOnClickListener(null)
        setInteractive(false)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    private fun setInteractive(enabled: Boolean) {
        for (v in arrayOf(contentArea, revealButton, deleteButton)) {
            v.isClickable = enabled
            v.isFocusable = enabled
        }
    }

    private fun applyActionGeometry(button: ImageView, palette: SensitiveCardPalette, marginStartPx: Int) {
        val lp = button.layoutParams as? LayoutParams
        if (lp == null || lp.width != palette.actionWidthPx || lp.height != palette.actionHeightPx ||
            lp.marginStart != marginStartPx
        ) {
            button.layoutParams = LayoutParams(palette.actionWidthPx, palette.actionHeightPx).apply {
                marginStart = marginStartPx
            }
        }
        val pad = palette.actionPaddingPx
        if (button.paddingLeft != pad) button.setPadding(pad, pad, pad, pad)
    }

    private fun roundedRect(fill: Int, cornerRadiusPx: Float, strokePx: Int = 0, strokeColor: Int = 0) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            if (strokePx > 0) setStroke(strokePx, strokeColor)
            cornerRadius = cornerRadiusPx
        }

    private fun dp(value: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics).toInt()

    companion object {
        private const val LOCK_OPEN_ANIM_MS = 160L
        private const val LOCK_CLOSE_ANIM_MS = 120L
    }

    /**
     * Keeps lock, badge, and copy time on one row when they fit, and wraps the
     * copy time onto a second line below the badge whenever narrow widths or
     * long localized labels would otherwise truncate the clock time.
     */
    private class MetaRowLayout(
        context: Context,
        private val lockGap: Int,
        private val timeGap: Int,
        private val rowGap: Int
    ) : ViewGroup(context) {
        private lateinit var lockView: View
        private lateinit var badgeView: View
        private lateinit var timeView: View
        private var wrapTime = false
        private var firstLineHeight = 0

        fun setChildren(lock: View, badge: View, time: View) {
            lockView = lock
            badgeView = badge
            timeView = time
            addView(lock)
            addView(badge)
            addView(time)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val widthMode = MeasureSpec.getMode(widthMeasureSpec)
            val maxWidth = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
            val bounded = widthMode != MeasureSpec.UNSPECIFIED && maxWidth > 0
            val unspec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

            val lockLp = lockView.layoutParams
            lockView.measure(
                MeasureSpec.makeMeasureSpec(lockLp.width.coerceAtLeast(0), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(lockLp.height.coerceAtLeast(0), MeasureSpec.EXACTLY)
            )
            val timeWidthSpec = if (bounded) MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST) else unspec
            timeView.measure(timeWidthSpec, unspec)

            val maxBadgeWidth = if (bounded) (maxWidth - lockView.measuredWidth - lockGap).coerceAtLeast(0) else 0
            val badgeWidthSpec = if (bounded) MeasureSpec.makeMeasureSpec(maxBadgeWidth, MeasureSpec.AT_MOST) else unspec
            badgeView.measure(badgeWidthSpec, unspec)

            val firstLineWidth = lockView.measuredWidth + lockGap + badgeView.measuredWidth
            wrapTime = bounded && firstLineWidth + timeGap + timeView.measuredWidth > maxWidth
            firstLineHeight = maxOf(
                lockView.measuredHeight,
                badgeView.measuredHeight,
                if (wrapTime) 0 else timeView.measuredHeight
            )
            val contentWidth = if (wrapTime) {
                maxOf(firstLineWidth, timeView.measuredWidth)
            } else {
                firstLineWidth + timeGap + timeView.measuredWidth
            }
            val totalHeight = paddingTop + paddingBottom + if (wrapTime) {
                firstLineHeight + rowGap + timeView.measuredHeight
            } else {
                firstLineHeight
            }
            val measuredW = if (widthMode == MeasureSpec.EXACTLY) {
                MeasureSpec.getSize(widthMeasureSpec)
            } else {
                resolveSize(contentWidth + paddingLeft + paddingRight, widthMeasureSpec)
            }
            setMeasuredDimension(measuredW, resolveSize(totalHeight, heightMeasureSpec))
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
            val contentLeft = paddingLeft
            val contentRight = (r - l) - paddingRight
            val rowTop = paddingTop

            fun placeHorizontal(child: View, startOffset: Int, top: Int) {
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                val left = if (rtl) contentRight - startOffset - cw else contentLeft + startOffset
                child.layout(left, top, left + cw, top + ch)
            }

            placeHorizontal(lockView, 0, rowTop + (firstLineHeight - lockView.measuredHeight) / 2)
            val badgeStart = lockView.measuredWidth + lockGap
            placeHorizontal(badgeView, badgeStart, rowTop + (firstLineHeight - badgeView.measuredHeight) / 2)

            if (wrapTime) {
                placeHorizontal(timeView, 0, rowTop + firstLineHeight + rowGap)
            } else {
                val timeStart = badgeStart + badgeView.measuredWidth + timeGap
                placeHorizontal(timeView, timeStart, rowTop + (firstLineHeight - timeView.measuredHeight) / 2)
            }
        }
    }
}

/**
 * Shared inline detail and edit overlay for normal (including pinned) clipboard entries.
 * Runs directly inside the host view container so it works cleanly in IME windows
 * without AlertDialog token issues, and supports both hardware and software input.
 * Sensitive entries are strictly rejected.
 */
internal class NormalEntryDetailOverlay(
    context: Context,
    private val accessible: () -> Boolean = { true },
    private val usesExternalImeHost: () -> Boolean,
    private val readPasteText: () -> String?,
    private val onEditModeChanged: (Boolean) -> Unit,
    private val onSaveEdit: (ClipboardHistoryEntry, String) -> Unit,
    private val onTogglePin: (ClipboardHistoryEntry) -> Unit,
    private val onDelete: (ClipboardHistoryEntry) -> Unit,
    private val onDismissed: () -> Unit
) : LinearLayout(context) {

    private var currentEntry: ClipboardHistoryEntry? = null
    private var editing = false
    private var palette = NormalDetailPalette.popupDefault(context)

    private val topBar: LinearLayout
    private val leadingButton: TextView
    private val closeIcon: ImageView
    private val titleView: TextView
    private val pinnedTag: TextView
    private val timeView: TextView
    private val saveButton: TextView

    private val detailScroll: ScrollView
    private val detailText: TextView
    private val detailActionBar: LinearLayout
    private val editActionBtn: LinearLayout
    private val editActionIcon: ImageView
    private val editActionLabel: TextView
    private val pinActionBtn: LinearLayout
    private val pinActionIcon: ImageView
    private val pinActionLabel: TextView
    private val deleteActionBtn: LinearLayout
    private val deleteActionIcon: ImageView
    private val deleteActionLabel: TextView

    private val editField: PanelEditText
    val editor: PanelEditor

    val isShowing: Boolean
        get() = visibility == View.VISIBLE && currentEntry != null

    val isEditing: Boolean
        get() = isShowing && editing

    val displayedEntry: ClipboardHistoryEntry?
        get() = currentEntry

    init {
        orientation = VERTICAL
        visibility = View.GONE
        isClickable = true
        isFocusable = true
        setPadding(dp(10f), dp(6f), dp(10f), dp(8f))

        topBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6f)
            }
        }

        closeIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_close_24)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val pad = dp(8f)
            setPadding(pad, pad, pad, pad)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.close)
            layoutParams = LayoutParams(dp(36f), dp(36f)).apply { marginEnd = dp(4f) }
            setOnClickListener { dismiss() }
        }

        leadingButton = TextView(context).apply {
            PlektraFonts.apply(this, PlektraFonts.Weight.MEDIUM)
            text = context.getString(R.string.clipboard_entry_edit_cancel)
            textSize = 13f
            gravity = Gravity.CENTER
            minHeight = dp(36f)
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6f)
            }
            setOnClickListener { exitEditToDetailOrDismiss() }
        }

        titleView = TextView(context).apply {
            PlektraFonts.apply(this, PlektraFonts.Weight.SEMIBOLD)
            textSize = 13.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            ViewCompat.setAccessibilityHeading(this, true)
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        pinnedTag = TextView(context).apply {
            PlektraFonts.apply(this, PlektraFonts.Weight.MEDIUM)
            text = context.getString(R.string.clipboard_entry_pinned_badge)
            textSize = 11f
            maxLines = 1
            setPadding(dp(6f), dp(2f), dp(6f), dp(2f))
            visibility = View.GONE
            layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6f)
            }
        }

        timeView = TextView(context).apply {
            PlektraFonts.apply(this)
            textSize = 11.5f
            maxLines = 1
            layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6f)
            }
        }

        saveButton = TextView(context).apply {
            PlektraFonts.apply(this, PlektraFonts.Weight.SEMIBOLD)
            text = context.getString(R.string.clipboard_entry_edit_save)
            textSize = 13f
            gravity = Gravity.CENTER
            minHeight = dp(36f)
            setPadding(dp(12f), dp(4f), dp(12f), dp(4f))
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6f)
            }
            setOnClickListener { commitEdit() }
        }

        topBar.addView(closeIcon)
        topBar.addView(leadingButton)
        topBar.addView(titleView)
        topBar.addView(pinnedTag)
        topBar.addView(timeView)
        topBar.addView(saveButton)
        addView(topBar)

        detailText = TextView(context).apply {
            PlektraFonts.apply(this)
            textSize = 14f
            setLineSpacing(0f, 1.15f)
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        detailScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            addView(detailText)
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        KeyboardMotionPolicy.configureScrollableView(detailScroll, context)
        addView(detailScroll)

        detailActionBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8f)
            }
        }

        fun makeActionChip(iconRes: Int, labelRes: Int, marginEndDp: Float): Triple<LinearLayout, ImageView, TextView> {
            val icon = ImageView(context).apply {
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LayoutParams(dp(15f), dp(15f)).apply { marginEnd = dp(4f) }
            }
            val label = TextView(context).apply {
                PlektraFonts.apply(this, PlektraFonts.Weight.MEDIUM)
                text = context.getString(labelRes)
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val chip = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
                minimumHeight = dp(40f)
                setPadding(dp(5f), dp(6f), dp(5f), dp(6f))
                isClickable = true
                isFocusable = true
                layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(marginEndDp)
                }
                addView(icon)
                addView(label)
            }
            return Triple(chip, icon, label)
        }

        val (eBtn, eIcon, eLabel) = makeActionChip(R.drawable.ic_edit_24, R.string.clipboard_entry_edit_action, 4f)
        editActionBtn = eBtn; editActionIcon = eIcon; editActionLabel = eLabel
        editActionBtn.setOnClickListener { currentEntry?.let { enterEditMode(it) } }

        val (pBtn, pIcon, pLabel) = makeActionChip(R.drawable.ic_clipboard_pin_24, R.string.clipboard_pin, 4f)
        pinActionBtn = pBtn; pinActionIcon = pIcon; pinActionLabel = pLabel
        pinActionBtn.setOnClickListener {
            val entry = currentEntry ?: return@setOnClickListener
            dismiss()
            onTogglePin(entry)
        }

        val (dBtn, dIcon, dLabel) = makeActionChip(R.drawable.delete_24, R.string.clipboard_delete, 0f)
        deleteActionBtn = dBtn; deleteActionIcon = dIcon; deleteActionLabel = dLabel
        deleteActionBtn.setOnClickListener {
            val entry = currentEntry ?: return@setOnClickListener
            dismiss()
            onDelete(entry)
        }

        detailActionBar.addView(editActionBtn)
        detailActionBar.addView(pinActionBtn)
        detailActionBar.addView(deleteActionBtn)
        addView(detailActionBar)

        editField = object : PanelEditText(context) {
            override fun onTextContextMenuItem(id: Int): Boolean = when (id) {
                android.R.id.paste, android.R.id.pasteAsPlainText -> {
                    readPasteText()?.let { handleTextInput(it) }
                    true
                }
                else -> super.onTextContextMenuItem(id)
            }
        }.apply {
            PlektraFonts.apply(this)
            hint = context.getString(R.string.clipboard_entry_edit_hint)
            textSize = 14f
            gravity = Gravity.TOP or Gravity.START
            minHeight = dp(52f)
            isCursorVisible = true
            isSingleLine = false
            isVerticalScrollBarEnabled = true
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            visibility = View.GONE
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    updateSaveEnabled()
                }
            })
        }
        KeyboardMotionPolicy.configureScrollableView(editField, context)
        addView(editField)
        editor = PanelEditor(
            editField,
            available = { isEditing && accessible() },
            onEnter = { ctrl -> if (ctrl) commitEdit() else handleTextInput("\n") },
            onEscape = ::exitEditToDetailOrDismiss,
            onClose = ::dismiss
        )

        applyPalette(palette)
    }

    fun applyPalette(newPalette: NormalDetailPalette) {
        palette = newPalette
        val surface = ClipboardContrast.opaqueSurface(palette.surfaceBackground)
        val secondary = ClipboardContrast.ensureReadableOn(palette.secondaryText, palette.primaryText, surface)
        val fieldSurface = ClipboardContrast.opaqueSurface(palette.fieldBackground)
        val fieldHint = ClipboardContrast.ensureReadableOn(palette.secondaryText, palette.primaryText, fieldSurface)
        val actionSurface = ClipboardContrast.opaqueSurface(palette.actionBackground)
        val actionFg = ClipboardContrast.ensureReadableOn(palette.primaryText, ClipboardContrast.textColorOnFill(actionSurface), actionSurface)

        setBackgroundColor(palette.surfaceBackground)
        closeIcon.setColorFilter(palette.primaryText)
        leadingButton.setTextColor(secondary)
        titleView.setTextColor(palette.primaryText)
        timeView.setTextColor(secondary)

        val badgeFill = ColorUtils.setAlphaComponent(palette.accent, 36)
        val badgeSurface = ColorUtils.compositeColors(badgeFill, surface)
        pinnedTag.setTextColor(ClipboardContrast.ensureReadableOn(palette.accent, palette.primaryText, badgeSurface))
        pinnedTag.background = roundedRect(badgeFill, dp(999f).toFloat())

        detailScroll.background = roundedRect(palette.fieldBackground, palette.cornerRadiusPx, dp(1f), palette.fieldBorder)
        detailText.setTextColor(palette.primaryText)

        for ((btn, icon, label) in listOf(
            Triple(editActionBtn, editActionIcon, editActionLabel),
            Triple(pinActionBtn, pinActionIcon, pinActionLabel),
            Triple(deleteActionBtn, deleteActionIcon, deleteActionLabel)
        )) {
            btn.background = roundedRect(palette.actionBackground, palette.cornerRadiusPx)
            icon.setColorFilter(actionFg)
            label.setTextColor(actionFg)
        }

        editField.background = roundedRect(palette.fieldBackground, palette.cornerRadiusPx, dp(1f), palette.accent)
        editField.setTextColor(ClipboardContrast.ensureReadableOn(palette.primaryText, ClipboardContrast.textColorOnFill(fieldSurface), fieldSurface))
        editField.setHintTextColor(fieldHint)
        updateSaveButtonStyle()
    }

    fun showDetail(entry: ClipboardHistoryEntry, newPalette: NormalDetailPalette) {
        if (entry.isSensitive) return
        val wasEditing = editing
        editor.detach()
        currentEntry = entry
        editing = false
        applyPalette(newPalette)
        bindDetailViews(entry)
        setModeVisibility(editMode = false)
        visibility = View.VISIBLE
        detailScroll.scrollTo(0, 0)
        if (wasEditing) {
            hideSystemSoftInput()
            onEditModeChanged(false)
        }
    }

    fun showEdit(entry: ClipboardHistoryEntry, newPalette: NormalDetailPalette) {
        if (entry.isSensitive) return
        currentEntry = entry
        applyPalette(newPalette)
        bindDetailViews(entry)
        visibility = View.VISIBLE
        enterEditMode(entry)
    }

    fun syncWithEntries(entries: List<ClipboardHistoryEntry>) {
        val current = currentEntry ?: return
        if (entries.none { it == current && !it.isSensitive }) {
            dismiss()
        }
    }

    fun dismiss() {
        val wasShowing = isShowing
        val wasEditing = editing
        editor.detach()
        currentEntry = null
        editing = false
        editField.setText("")
        visibility = View.GONE
        if (wasEditing) {
            hideSystemSoftInput()
            onEditModeChanged(false)
        }
        if (wasShowing) {
            onDismissed()
        }
    }

    fun handleTextInput(text: String) = editor.insert(text)

    private fun enterEditMode(entry: ClipboardHistoryEntry) {
        if (entry.isSensitive) return
        val wasEditing = editing
        editing = true
        setModeVisibility(editMode = true)
        editField.setText(entry.text)
        editField.setSelection(editField.text?.length ?: 0)
        editField.showSoftInputOnFocus = !usesExternalImeHost()
        updateSaveEnabled()
        editor.focus()
        if (!usesExternalImeHost()) {
            editField.post {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(editField, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        if (!wasEditing) {
            onEditModeChanged(true)
        }
    }

    private fun exitEditToDetailOrDismiss() {
        val entry = currentEntry
        if (entry == null) {
            dismiss()
            return
        }
        if (editing) {
            editor.detach()
            editing = false
            editField.setText("")
            hideSystemSoftInput()
            bindDetailViews(entry)
            setModeVisibility(editMode = false)
            onEditModeChanged(false)
        } else {
            dismiss()
        }
    }

    private fun commitEdit() {
        val entry = currentEntry ?: return
        if (entry.isSensitive) {
            dismiss()
            return
        }
        val updatedText = editField.text?.toString().orEmpty()
        if (updatedText.isEmpty()) return
        dismiss()
        if (updatedText != entry.text) {
            onSaveEdit(entry, updatedText)
        }
    }

    private fun bindDetailViews(entry: ClipboardHistoryEntry) {
        titleView.text = context.getString(R.string.clipboard_entry_detail_title)
        pinnedTag.visibility = if (entry.isPinned) View.VISIBLE else View.GONE
        timeView.text = ClipboardPrivacyUi.formatCopyTime(context, entry.timeStamp)
        detailText.text = entry.text
        pinActionIcon.setImageResource(
            if (entry.isPinned) R.drawable.ic_clipboard_pin_off_24 else R.drawable.ic_clipboard_pin_24
        )
        pinActionLabel.text = context.getString(
            if (entry.isPinned) R.string.clipboard_unpin else R.string.clipboard_pin
        )
    }

    private fun setModeVisibility(editMode: Boolean) {
        closeIcon.visibility = if (editMode) View.GONE else View.VISIBLE
        leadingButton.visibility = if (editMode) View.VISIBLE else View.GONE
        pinnedTag.visibility = if (!editMode && currentEntry?.isPinned == true) View.VISIBLE else View.GONE
        timeView.visibility = if (editMode) View.GONE else View.VISIBLE
        saveButton.visibility = if (editMode) View.VISIBLE else View.GONE
        titleView.text = context.getString(
            if (editMode) R.string.clipboard_entry_edit_title else R.string.clipboard_entry_detail_title
        )
        detailScroll.visibility = if (editMode) View.GONE else View.VISIBLE
        detailActionBar.visibility = if (editMode) View.GONE else View.VISIBLE
        editField.visibility = if (editMode) View.VISIBLE else View.GONE
    }

    private fun hideSystemSoftInput() {
        if (!usesExternalImeHost()) {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(editField.windowToken, 0)
        }
    }

    private fun updateSaveEnabled() {
        val canSave = !editField.text.isNullOrEmpty()
        saveButton.isEnabled = canSave
        saveButton.alpha = if (canSave) 1f else 0.45f
    }

    private fun updateSaveButtonStyle() {
        saveButton.background = roundedRect(palette.accent, palette.cornerRadiusPx)
        saveButton.setTextColor(ClipboardContrast.textColorOnFill(palette.accent))
    }

    private fun roundedRect(fill: Int, cornerRadiusPx: Float, strokePx: Int = 0, strokeColor: Int = 0) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            if (strokePx > 0) setStroke(strokePx, strokeColor)
            cornerRadius = cornerRadiusPx
        }

    private fun dp(value: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics).toInt()
}

/**
 * Shared lifecycle controller for temporary reveal, masking preference observation,
 * and live retention countdown ticks across both clipboard history views.
 */
internal class SensitiveClipboardSessionController(
    private val context: Context,
    private val manager: ClipboardHistoryManager,
    private val isActive: () -> Boolean,
    private val currentEntries: () -> List<ClipboardHistoryEntry>,
    private val onUpdateSensitiveViews: (now: Long, animateLock: Boolean) -> Unit,
    private val onCancelActiveHolds: () -> Unit,
    private val onRefreshNeeded: () -> Unit,
    private val defaultAnchor: () -> View
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var prefRegistered = false
    private var windowFocusLost = false
    private var clearingReveal = false
    private var revealedEntry: ClipboardHistoryEntry? = null

    val revealedEntryId: Long?
        get() = revealedEntry?.id

    var fullyMaskSensitive: Boolean = ClipboardPrivacyPreferences.isFullyMaskSensitive(context)
        private set

    private val accessibilityRevealTimeout = Runnable {
        if (revealedEntry != null) clearReveal(announce = true, animate = false)
    }
    private val countdownTick = Runnable { onCountdownTick() }
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == ClipboardPrivacyPreferences.KEY_FULLY_MASK_SENSITIVE) {
            val action = {
                fullyMaskSensitive = ClipboardPrivacyPreferences.isFullyMaskSensitive(context)
                clearReveal(animate = false)
                onUpdateSensitiveViews(System.currentTimeMillis(), false)
            }
            if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
        }
    }

    fun registerPreferences() {
        windowFocusLost = false
        refreshMaskPreference()
        if (prefRegistered) return
        SettingsManager.getPreferences(context).registerOnSharedPreferenceChangeListener(preferenceListener)
        prefRegistered = true
    }

    fun unregisterPreferences() {
        if (!prefRegistered) return
        SettingsManager.getPreferences(context).unregisterOnSharedPreferenceChangeListener(preferenceListener)
        prefRegistered = false
    }

    fun refreshMaskPreference() {
        fullyMaskSensitive = ClipboardPrivacyPreferences.isFullyMaskSensitive(context)
    }

    fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        windowFocusLost = !hasWindowFocus
        if (!hasWindowFocus) {
            clearReveal(animate = false)
        }
    }

    fun isEntryLiveAndFocused(entry: ClipboardHistoryEntry): Boolean {
        if (windowFocusLost || !isActive() || !manager.isHistoryAccessible() || !entry.isSensitive) return false
        val live = manager.getHistoryEntryContent(entry.id) ?: return false
        return live.isSensitive && live.timeStamp == entry.timeStamp && live.text == entry.text
    }

    fun canReveal(entry: ClipboardHistoryEntry): Boolean =
        isEntryLiveAndFocused(entry) && !(entry.isOtp && !fullyMaskSensitive)

    fun matchesRevealed(entry: ClipboardHistoryEntry): Boolean {
        val current = revealedEntry ?: return false
        return current.id == entry.id && current.timeStamp == entry.timeStamp && current.text == entry.text
    }

    fun isRevealed(entry: ClipboardHistoryEntry): Boolean =
        matchesRevealed(entry) && canReveal(entry)

    fun startHoldReveal(entry: ClipboardHistoryEntry) {
        if (!canReveal(entry)) {
            clearReveal(animate = false)
            if (manager.isHistoryAccessible()) onRefreshNeeded()
            return
        }
        mainHandler.removeCallbacks(accessibilityRevealTimeout)
        if (revealedEntry != entry) {
            revealedEntry = entry
            onUpdateSensitiveViews(System.currentTimeMillis(), true)
        }
    }

    fun endHoldReveal(entryId: Long) {
        if (revealedEntry?.id == entryId) clearReveal(animate = true)
    }

    fun toggleAccessibilityReveal(entry: ClipboardHistoryEntry, anchor: View) {
        if (!canReveal(entry)) {
            clearReveal(animate = false)
            if (manager.isHistoryAccessible()) onRefreshNeeded()
            return
        }
        if (isRevealed(entry)) {
            clearReveal(announce = true, anchor = anchor, animate = true)
        } else {
            mainHandler.removeCallbacks(accessibilityRevealTimeout)
            revealedEntry = entry
            onUpdateSensitiveViews(System.currentTimeMillis(), true)
            mainHandler.postDelayed(accessibilityRevealTimeout, ClipboardPrivacyUi.ACCESSIBILITY_REVEAL_TIMEOUT_MS)
            ClipboardPrivacyUi.announceForAccessibilityCompat(
                anchor,
                context.getString(R.string.clipboard_privacy_a11y_revealed_announcement)
            )
        }
    }

    fun clearReveal(
        announce: Boolean = false,
        anchor: View = defaultAnchor(),
        updateViews: Boolean = true,
        animate: Boolean = false
    ) {
        if (clearingReveal) return
        clearingReveal = true
        try {
            mainHandler.removeCallbacks(accessibilityRevealTimeout)
            onCancelActiveHolds()
            val wasRevealed = revealedEntry != null
            revealedEntry = null
            if (wasRevealed) {
                if (updateViews) onUpdateSensitiveViews(System.currentTimeMillis(), animate)
                if (announce) {
                    ClipboardPrivacyUi.announceForAccessibilityCompat(
                        anchor,
                        context.getString(R.string.clipboard_privacy_a11y_hidden_announcement)
                    )
                }
            }
        } finally {
            clearingReveal = false
        }
    }

    fun syncWithEntries(entries: List<ClipboardHistoryEntry>) {
        val current = revealedEntry
        if (current != null && entries.none {
                it.id == current.id && it.isSensitive &&
                    it.timeStamp == current.timeStamp && it.text == current.text
            }
        ) {
            clearReveal(animate = false)
        }
        scheduleCountdown(entries)
    }

    fun onLockedOrInactive() {
        clearReveal(animate = false)
        stopCountdown()
    }

    fun scheduleCountdown(
        entries: List<ClipboardHistoryEntry> = currentEntries(),
        now: Long = System.currentTimeMillis()
    ) {
        stopCountdown()
        if (!isActive() || !manager.isHistoryAccessible()) return
        val delayMs = ClipboardPrivacyUi.nextCountdownTickDelayMs(entries, manager, now) ?: return
        mainHandler.postDelayed(countdownTick, delayMs)
    }

    fun stopCountdown() {
        mainHandler.removeCallbacks(countdownTick)
    }

    private fun onCountdownTick() {
        if (!isActive() || !manager.isHistoryAccessible()) {
            onLockedOrInactive()
            return
        }
        val entries = currentEntries()
        val now = System.currentTimeMillis()
        val hasExpired = entries.any { entry ->
            entry.isSensitive && manager.expiresAt(entry).let { it != Long.MAX_VALUE && it <= now }
        }
        if (hasExpired) {
            onRefreshNeeded()
            return
        }
        onUpdateSensitiveViews(now, false)
        scheduleCountdown(entries, now)
    }
}

/**
 * Shared formatting, TalkBack description, and press-and-hold touch helpers
 * for sensitive clipboard entries.
 */
internal object ClipboardPrivacyUi {
    const val ACCESSIBILITY_REVEAL_TIMEOUT_MS = 5_000L
    private val MASK_RUN_REGEX = Regex("[•*·]+")

    fun badgeLabel(context: Context, entry: ClipboardHistoryEntry): String = context.getString(
        when {
            entry.isOtp -> R.string.clipboard_privacy_otp_label
            entry.isPossibleCode -> R.string.clipboard_privacy_possible_code_label
            else -> R.string.clipboard_privacy_sensitive_label
        }
    )

    fun formatCopyTime(context: Context, timeStamp: Long): String =
        DateFormat.getTimeFormat(context).format(Date(timeStamp))

    fun formatRetention(
        context: Context,
        expiresAt: Long,
        spoken: Boolean,
        now: Long = System.currentTimeMillis()
    ): String {
        if (expiresAt == Long.MAX_VALUE) return context.getString(R.string.clipboard_privacy_retention_until_deleted)
        val remainingMs = (expiresAt - now).coerceAtLeast(0L)
        if (remainingMs == 0L) return context.getString(R.string.clipboard_privacy_retention_expiring)
        val duration = if (spoken) formatSpokenDuration(context, remainingMs) else formatShortDuration(context, remainingMs)
        val templateRes = if (spoken) R.string.clipboard_privacy_a11y_retention_remaining
            else R.string.clipboard_privacy_retention_remaining
        return context.getString(templateRes, duration)
    }

    /**
     * Never exposes [ClipboardHistoryEntry.text] for masked entries unless [revealed] is true.
     * Visible OTPs (`entry.isOtp && !fullyMasked`) intentionally expose their plaintext value.
     */
    fun buildSensitiveContentDescription(
        context: Context,
        entry: ClipboardHistoryEntry,
        revealed: Boolean,
        fullyMasked: Boolean,
        expiresAt: Long,
        now: Long = System.currentTimeMillis()
    ): String {
        val visibleOtp = entry.isOtp && !fullyMasked
        val typeLabel = context.getString(
            when {
                entry.isOtp -> R.string.clipboard_privacy_otp_a11y
                entry.isPossibleCode -> R.string.clipboard_privacy_possible_code_a11y
                else -> R.string.clipboard_privacy_sensitive_a11y
            }
        )
        val previewPart = when {
            visibleOtp -> context.getString(R.string.clipboard_privacy_a11y_visible_value, entry.maskedPreview(false))
            revealed -> context.getString(R.string.clipboard_privacy_a11y_revealed_value, entry.text)
            else -> describeMaskedPreviewForAccessibility(context, entry.maskedPreview(fullyMasked))
        }
        val copiedPart = context.getString(R.string.clipboard_privacy_a11y_copied_at, formatCopyTime(context, entry.timeStamp))
        val retentionPart = formatRetention(context, expiresAt, spoken = true, now = now)
        return listOf(typeLabel, previewPart, copiedPart, retentionPart).joinToString(", ")
    }

    fun nextCountdownTickDelayMs(
        entries: List<ClipboardHistoryEntry>,
        manager: ClipboardHistoryManager,
        now: Long = System.currentTimeMillis()
    ): Long? {
        var minRemaining = Long.MAX_VALUE
        for (entry in entries) {
            if (!entry.isSensitive) continue
            val expiresAt = manager.expiresAt(entry)
            if (expiresAt == Long.MAX_VALUE) continue
            val remaining = expiresAt - now
            if (remaining < minRemaining) minRemaining = remaining
        }
        if (minRemaining == Long.MAX_VALUE) return null
        return when {
            minRemaining <= 0L -> 250L
            minRemaining <= 65_000L -> 1_000L
            else -> 15_000L
        }
    }

    fun installSensitiveCardAccessibility(
        view: View,
        context: Context,
        canToggleReveal: Boolean,
        revealed: Boolean,
        onToggleReveal: () -> Unit,
        onDelete: () -> Unit
    ) {
        val pasteLabel = context.getString(R.string.clipboard_privacy_action_paste)
        val revealLabel = context.getString(
            if (revealed) R.string.clipboard_privacy_action_hide else R.string.clipboard_privacy_action_reveal
        )
        val deleteLabel = context.getString(R.string.clipboard_delete)
        ViewCompat.setAccessibilityDelegate(view, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat(AccessibilityNodeInfoCompat.ACTION_CLICK, pasteLabel))
                if (canToggleReveal) {
                    info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat(R.id.action_clipboard_toggle_reveal, revealLabel))
                }
                info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat(R.id.action_clipboard_delete, deleteLabel))
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean = when (action) {
                R.id.action_clipboard_toggle_reveal -> {
                    if (canToggleReveal) onToggleReveal()
                    true
                }
                R.id.action_clipboard_delete -> { onDelete(); true }
                else -> super.performAccessibilityAction(host, action, args)
            }
        })
    }

    fun installNormalCardAccessibility(view: View, context: Context) {
        val pasteLabel = context.getString(R.string.clipboard_privacy_action_paste)
        val detailsLabel = context.getString(R.string.clipboard_privacy_action_details)
        ViewCompat.setAccessibilityDelegate(view, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat(AccessibilityNodeInfoCompat.ACTION_CLICK, pasteLabel))
                info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat(AccessibilityNodeInfoCompat.ACTION_LONG_CLICK, detailsLabel))
            }
        })
    }

    /**
     * Press-and-hold reveal touch controller.
     * - [immediate] = true (reveal button): reveals on ACTION_DOWN, hides on release/cancel/out-of-bounds;
     *   leaves [View.OnClickListener] for TalkBack / keyboard toggle.
     * - [immediate] = false (card body): short tap invokes [View.performClick] (paste); holding past
     *   long-press timeout reveals while held and hides on release/cancel/out-of-bounds without pasting.
     */
    class HoldToRevealController(
        private val view: View,
        private val immediate: Boolean,
        private val isAccessible: () -> Boolean,
        private val shouldReveal: () -> Boolean = { true },
        private val onHoldStart: () -> Unit,
        private val onHoldEnd: () -> Unit
    ) : View.OnTouchListener {
        private val touchSlop = ViewConfiguration.get(view.context).scaledTouchSlop.toFloat()
        private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
        private var activePointerId = MotionEvent.INVALID_POINTER_ID
        private var downX = 0f
        private var downY = 0f
        private var suppressClick = false
        private var revealedByHold = false
        val isHoldingOrPending: Boolean
            get() = revealedByHold || activePointerId != MotionEvent.INVALID_POINTER_ID

        private val revealRunnable = Runnable {
            if (suppressClick || activePointerId == MotionEvent.INVALID_POINTER_ID ||
                !isAccessible() || !view.isAttachedToWindow
            ) {
                return@Runnable
            }
            if (shouldReveal()) {
                enterHold(HapticFeedbackConstants.LONG_PRESS)
            } else {
                // Already-visible OTP: disarm tap on hold without masking or re-revealing.
                suppressClick = true
                view.isPressed = false
            }
        }

        private fun enterHold(haptic: Int) {
            suppressClick = true
            revealedByHold = true
            view.parent?.requestDisallowInterceptTouchEvent(true)
            view.performHapticFeedback(haptic)
            onHoldStart()
        }

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            if (!isAccessible()) {
                val hadGesture = activePointerId != MotionEvent.INVALID_POINTER_ID || revealedByHold
                abort(notifyEnd = true)
                return hadGesture || event.actionMasked != MotionEvent.ACTION_DOWN
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    abort(notifyEnd = false)
                    activePointerId = event.getPointerId(0)
                    downX = event.x
                    downY = event.y
                    suppressClick = false
                    v.isPressed = true
                    if (immediate) enterHold(HapticFeedbackConstants.VIRTUAL_KEY)
                    else v.postDelayed(revealRunnable, longPressTimeout)
                    return true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    abort(notifyEnd = true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (activePointerId == MotionEvent.INVALID_POINTER_ID) return true
                    val pointerIndex = event.findPointerIndex(activePointerId)
                    if (pointerIndex < 0 || event.pointerCount > 1) {
                        abort(notifyEnd = true)
                        return true
                    }
                    val x = event.getX(pointerIndex)
                    val y = event.getY(pointerIndex)
                    val outside = isOutsideBounds(v, x, y, touchSlop)
                    if (revealedByHold) {
                        if (outside) abort(notifyEnd = true)
                    } else if (outside || hypot((x - downX).toDouble(), (y - downY).toDouble()) > touchSlop) {
                        suppressClick = true
                        v.removeCallbacks(revealRunnable)
                        v.isPressed = false
                    }
                    return true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    abort(notifyEnd = true)
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val pointerIndex = event.actionIndex
                    val isActivePointer = activePointerId != MotionEvent.INVALID_POINTER_ID &&
                        event.getPointerId(pointerIndex) == activePointerId
                    val inside = isActivePointer &&
                        !isOutsideBounds(v, event.getX(pointerIndex), event.getY(pointerIndex), touchSlop)
                    val shouldClick = !immediate && !suppressClick && !revealedByHold && inside
                    abort(notifyEnd = true)
                    if (shouldClick) v.performClick()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    abort(notifyEnd = true)
                    return true
                }
            }
            return false
        }

        fun abort(notifyEnd: Boolean = false) {
            view.removeCallbacks(revealRunnable)
            view.isPressed = false
            view.parent?.requestDisallowInterceptTouchEvent(false)
            activePointerId = MotionEvent.INVALID_POINTER_ID
            suppressClick = true
            if (revealedByHold) {
                revealedByHold = false
                if (notifyEnd) onHoldEnd()
            }
        }
    }

    @Suppress("DEPRECATION")
    fun announceForAccessibilityCompat(view: View, text: CharSequence) {
        view.announceForAccessibility(text)
    }

    private fun isOutsideBounds(view: View, x: Float, y: Float, slop: Float): Boolean =
        x < -slop || y < -slop || x > view.width + slop || y > view.height + slop

    private fun describeMaskedPreviewForAccessibility(context: Context, maskedPreview: String): String {
        if (maskedPreview.isEmpty() || maskedPreview.all { it == '•' || it == '*' || it == '·' || it.isWhitespace() }) {
            return context.getString(R.string.clipboard_privacy_a11y_fully_masked)
        }
        val parts = maskedPreview.split(MASK_RUN_REGEX)
        return if (parts.size == 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty()) {
            context.getString(R.string.clipboard_privacy_a11y_masked_bounds, parts[0], parts[1])
        } else {
            context.getString(R.string.clipboard_privacy_a11y_masked)
        }
    }

    private fun formatShortDuration(context: Context, remainingMs: Long): String {
        if (remainingMs <= 60_000L) {
            val seconds = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L).toInt()
            return context.getString(R.string.clipboard_privacy_duration_seconds_short, seconds)
        }
        val totalMinutes = ((remainingMs + 59_999L) / 60_000L).coerceAtLeast(1L).toInt()
        if (totalMinutes < 60) {
            return context.getString(R.string.clipboard_privacy_duration_minutes_short, totalMinutes)
        }
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return if (minutes == 0) context.getString(R.string.clipboard_privacy_duration_hours_short, hours)
        else context.getString(R.string.clipboard_privacy_duration_hours_minutes_short, hours, minutes)
    }

    private fun formatSpokenDuration(context: Context, remainingMs: Long): String {
        val res = context.resources
        if (remainingMs <= 60_000L) {
            val seconds = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L).toInt()
            return res.getQuantityString(R.plurals.clipboard_privacy_a11y_seconds, seconds, seconds)
        }
        val totalMinutes = ((remainingMs + 59_999L) / 60_000L).coerceAtLeast(1L).toInt()
        if (totalMinutes < 60) {
            return res.getQuantityString(R.plurals.clipboard_privacy_a11y_minutes, totalMinutes, totalMinutes)
        }
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        val hoursText = res.getQuantityString(R.plurals.clipboard_privacy_a11y_hours, hours, hours)
        if (minutes == 0) return hoursText
        val minutesText = res.getQuantityString(R.plurals.clipboard_privacy_a11y_minutes, minutes, minutes)
        return context.getString(R.string.clipboard_privacy_a11y_hours_minutes, hoursText, minutesText)
    }
}
