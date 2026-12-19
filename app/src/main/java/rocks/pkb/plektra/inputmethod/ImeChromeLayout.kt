package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.content.res.Configuration
import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Outline
import android.graphics.Path
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.LinearLayout
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import rocks.pkb.plektra.R
import rocks.pkb.plektra.inputmethod.ui.LedStatusView

internal class ImeChromeLayout(context: Context) : LinearLayout(context), rocks.pkb.plektra.inputmethod.bar.BarChrome {
    override val geometry = KeyboardBarGeometry(context)
    override val contentBottom: Int get() = (height - paddingBottom).coerceAtLeast(0)
    /** The contour bar mode of this chrome; see `inputmethod/bar/ContourShell.kt`. */
    val contourShell = rocks.pkb.plektra.inputmethod.bar.ContourShell(this, geometry)
    var ledOnlyReservedHeightPx: Int? = null
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
            invalidate()
        }
    private val screenAwakeController = ImeTouchScreenAwakeController(context)
    private var ledTouchActive = false
    var regularCornerColors: Pair<Int, Int> = Color.BLACK to Color.BLACK
    var compactCornerColors: Pair<Int, Int> = Color.BLACK to Color.BLACK
    var bottomFillColors: Pair<Int, Int> = Color.BLACK to Color.BLACK
    private val cornerFillPaint = Paint()
    private var clipRevision = -1L
    private var foldScope: CoroutineScope? = null
    private var foldingFeatures: List<FoldingFeature> = emptyList()
    private var modeTransitionStartHeight: Int? = null
    private var animatedHeight: Int? = null
    private var heightAnimator: ValueAnimator? = null
    private val calibrationPreviewListener: () -> Unit = {
        // The contour bar reads the calibration (preview included) when it rebuilds after layout.
        geometry.refreshSettings(forceCalibration = true)
        applyBottomCornerClip()
        requestLayout()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        rocks.pkb.plektra.T2eCornerCalibration.addPreviewListener(calibrationPreviewListener)
        foldScope = CoroutineScope(Dispatchers.Main.immediate + Job()).also { scope ->
            scope.launch {
                try {
                    WindowInfoTracker.getOrCreate(context).windowLayoutInfo(context).collect { info ->
                        foldingFeatures = info.displayFeatures.filterIsInstance<FoldingFeature>()
                        android.util.Log.d("PlektraFold", "features=$foldingFeatures")
                        requestLayout()
                    }
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    android.util.Log.w("PlektraFold", "Folding information unavailable", error)
                }
            }
        }
    }

    internal fun drawTransparentArtwork(canvas: Canvas) {
        // Structural row backgrounds must not fill the space behind LED rails.
        // Individual keys and custom keyboard surfaces keep their own drawing.
        val backgrounds = mutableListOf<Pair<ViewGroup, android.graphics.drawable.Drawable>>()
        fun clearContainerBackgrounds(group: ViewGroup) {
            if (group === this || group.getTag(R.id.keyboard_artwork_container) == true) {
                group.background?.let { backgrounds += group to it; group.background = null }
            }
            for (i in 0 until group.childCount) {
                (group.getChildAt(i) as? ViewGroup)?.let(::clearContainerBackgrounds)
            }
        }
        try {
            clearContainerBackgrounds(this)
            dispatchDraw(canvas)
        } finally {
            backgrounds.forEach { (group, drawable) -> group.background = drawable }
        }
    }

    override fun draw(canvas: Canvas) {
        drawChrome(canvas)
        rocks.pkb.plektra.DebugShowcaseExport.afterDraw(this)
    }

    private fun drawChrome(canvas: Canvas) {
        if (ledOnlyReservedHeightPx != null) {
            super.draw(canvas)
            return
        }
        val radii = bottomCornerRadiiPx
        if (radii != null) {
            drawStatusRowSideFill(canvas, radii)
        }
        if (fillDisplayCorners || radii == null || radii.first <= 0 && radii.second <= 0) {
            super.draw(canvas)
            return
        }
        val path = geometry.displayPathRef(width.toFloat(), contentBottom.toFloat()) ?: return
        val bottomContour = geometry.bottomContourPathRef(width.toFloat(), contentBottom.toFloat()) ?: return
        cornerFillPaint.color = bottomFillColors.first
        cornerFillPaint.style = Paint.Style.STROKE
        cornerFillPaint.strokeWidth = 2f * resources.displayMetrics.density
        cornerFillPaint.strokeCap = Paint.Cap.ROUND
        canvas.drawPath(bottomContour, cornerFillPaint)
        cornerFillPaint.style = Paint.Style.FILL

        val contentSave = canvas.save()
        canvas.clipPath(path)
        super.draw(canvas)
        canvas.restoreToCount(contentSave)
    }

    private fun drawStatusRowSideFill(canvas: Canvas, radii: Pair<Int, Int>) {
        val row = nestedRow ?: return
        val colors = if (row === compactStatusRow) compactCornerColors else regularCornerColors
        cornerFillPaint.style = Paint.Style.FILL
        cornerFillPaint.color = colors.first
        canvas.drawRect(0f, row.top.toFloat(), radii.first.toFloat(), row.bottom.toFloat(), cornerFillPaint)
        cornerFillPaint.color = colors.second
        canvas.drawRect(
            (width - radii.second).toFloat(),
            row.top.toFloat(),
            width.toFloat(),
            row.bottom.toFloat(),
            cornerFillPaint
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val row = nestedRow ?: return
        val radii = bottomCornerRadiiPx ?: return
        val colors = if (row === compactStatusRow) compactCornerColors else regularCornerColors
        // Continue the row's themed surface to the bottom of the display.
        // Children draw afterward, keeping the modifier lights above the fill.
        cornerFillPaint.color = if (row === compactStatusRow) bottomFillColors.second else bottomFillColors.first
        canvas.drawRect(0f, row.bottom.toFloat(), width.toFloat(), height.toFloat(), cornerFillPaint)
        cornerFillPaint.color = colors.second
        canvas.drawRect((width - radii.second).toFloat(), row.bottom.toFloat(), width.toFloat(), height.toFloat(), cornerFillPaint)
    }
    var indicatorView: View? = null
    var expandedSurfaceView: View? = null
    var compactStatusRow: View? = null
    var contourIntegratedIndicators: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            geometry.ledsVisible = value
            applyBottomCornerClip()
            requestLayout()
            invalidate()
        }
    var onLedGeometryChanged: (() -> Unit)? = null
    /**
     * Keeps the nested suggestions row at its own height. The LED band below it keeps
     * the themed fill instead of the row being stretched to meet the contour.
     */
    var compactNestedRow: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }
    private var nestedRow: View? = null
    private var originalRowMargins = intArrayOf(0, 0, 0)
    private var originalRowOutline: ViewOutlineProvider? = null
    private var originalRowClip = false
    private var originalRowMinHeight = 0
    private var nestedRowMinHeight = 0
    private var originalRowPaddingBottom = 0

    private fun updateNestedStatusRow() {
        indicatorView?.layoutParams?.height = ViewGroup.LayoutParams.WRAP_CONTENT
        (indicatorView?.layoutParams as? LayoutParams)?.topMargin = 0
        expandedSurfaceView?.clipToOutline = false
        nestedRow?.let { row ->
            (row.layoutParams as LayoutParams).apply {
                leftMargin = originalRowMargins[0]
                rightMargin = originalRowMargins[1]
                bottomMargin = originalRowMargins[2]
            }
            row.outlineProvider = originalRowOutline
            row.clipToOutline = originalRowClip
            // The row owner may have resized the row since; keep its value over the saved one.
            if (row.minimumHeight == nestedRowMinHeight) row.minimumHeight = originalRowMinHeight
            row.setPadding(row.paddingLeft, row.paddingTop, row.paddingRight, originalRowPaddingBottom)
        }
        nestedRow = null
        val radii = bottomCornerRadiiPx ?: return
        if (expandedSurfaceView?.visibility == View.VISIBLE && indicatorView?.visibility == View.VISIBLE) {
            if (!contourIntegratedIndicators) return
            val density = resources.displayMetrics.density
            val radius = maxOf(radii.first, radii.second)
            val ledHeight = radius + density.toInt()
            (indicatorView?.layoutParams as? LayoutParams)?.apply {
                height = ledHeight
                topMargin = -ledHeight
            }
            return
        }
        if (softwareKeyboardModeActive || expandedSurfaceView?.visibility != View.GONE ||
            indicatorView?.visibility != View.VISIBLE || surfaceView?.visibility != View.VISIBLE
        ) return
        val surfaceIndex = indexOfChild(surfaceView)
        val row = (surfaceIndex - 1 downTo 0)
            .map(::getChildAt).firstOrNull { it.visibility == View.VISIBLE } ?: return
        val params = row.layoutParams as LayoutParams
        nestedRow = row
        originalRowMargins = intArrayOf(params.leftMargin, params.rightMargin, params.bottomMargin)
        originalRowOutline = row.outlineProvider
        originalRowClip = row.clipToOutline
        originalRowMinHeight = row.minimumHeight
        originalRowPaddingBottom = row.paddingBottom
        if (contourIntegratedIndicators) {
            val calibration = geometry.calibration
            val edgeInset = kotlin.math.ceil((calibration.offsetPx - calibration.shiftYPx).coerceAtLeast(0f)).toInt()
            row.setPadding(row.paddingLeft, row.paddingTop, row.paddingRight, minOf(row.paddingBottom, edgeInset))
        }
        // Reserve a dedicated band so both LED rows remain visibly separate.
        val inset = if (contourIntegratedIndicators) 0 else
            (LedStatusView.LED_ZONE_HEIGHT_DP * resources.displayMetrics.density).toInt()
        val radius = maxOf(radii.first, radii.second)
        val stripTop = (resources.displayMetrics.density).toInt()
        // The LED surface draws first; overlap its empty center with the row.
        val requestedRowHeight = params.height.coerceAtLeast(0)
        val bottomInset = inset
        indicatorView?.layoutParams?.height = maxOf(radius + stripTop, requestedRowHeight + bottomInset)
        // A fixed-height row does not honor minimumHeight during measurement.
        // Overlapping more than that height puts the LED surface above the
        // row's top, while LinearLayout still reserves its full height below.
        // onLayout expands the row to meet the LEDs after measurement.
        val overlap = if (params.height >= 0) requestedRowHeight
            else (radius + stripTop - inset).coerceAtLeast(0)
        params.bottomMargin -= overlap
        row.minimumHeight = maxOf(originalRowMinHeight, overlap)
        nestedRowMinHeight = row.minimumHeight
        // Each outer button draws against the calibrated contour; the chrome clips the display edge.
        row.outlineProvider = originalRowOutline
        row.clipToOutline = false
        row.invalidateOutline()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (softwareKeyboardModeActive && animatedHeight != null) {
            val childrenBottom = (0 until childCount).map { getChildAt(it) }
                .filter { it.visibility != View.GONE }.maxOfOrNull { it.bottom } ?: height
            val offset = contentBottom - childrenBottom
            for (index in 0 until childCount) getChildAt(index).offsetTopAndBottom(offset)
        }
        updateLedConstraintTop()
        rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.updateRows(this)
        contourShell.afterLayout()
        val row = nestedRow as? ViewGroup
        if (row == null) return
        val originalContentHeight = row.height
        // A fixed-height row can be shorter than the requested overlap.
        // Anchor its actual bottom to the inner LED contour after layout.
        // The straight lower indicators occupy only the lower LED row;
        // their top edge is closer to the bottom than the two-row side arcs.
        val bottomInset = if (contourIntegratedIndicators) 0 else
            (LedStatusView.LED_ZONE_HEIGHT_DP * resources.displayMetrics.density).toInt()
        surfaceView?.let { surface ->
            val targetBottom = surface.bottom - bottomInset
            val extraHeight = (targetBottom - row.bottom).coerceAtLeast(0)
            // Fill the space up to the row's original top instead of translating
            // a short row downward and exposing an empty band above it.
            fun extendContent(view: View) {
                // A full-height child starts at its parent's content top. Its own top can lag behind:
                // a centred child, such as a Slim button group, is re-centred in the already
                // extended row on the next pass and would otherwise keep that lower top, so the
                // shared row's buttons ended lower than its suggestion tiles.
                val oldTop = if (view === row) view.top
                    else (view.parent as View).paddingTop + ((view.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0)
                val oldLeft = view.left
                val oldWidth = view.width
                val oldHeight = view.height
                if (contourIntegratedIndicators && view is ViewGroup) {
                    val calibration = geometry.calibration
                    val inset = kotlin.math.ceil((calibration.offsetPx - calibration.shiftYPx).coerceAtLeast(0f)).toInt()
                    view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, minOf(view.paddingBottom, inset))
                }
                val targetHeight = if (view === row) oldHeight + extraHeight
                    else ((view.parent as View).height - (view.parent as View).paddingBottom - oldTop).coerceAtLeast(0)
                view.measure(
                    MeasureSpec.makeMeasureSpec(oldWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(targetHeight, MeasureSpec.EXACTLY)
                )
                view.layout(oldLeft, oldTop, oldLeft + oldWidth, oldTop + targetHeight)
                if (view is ViewGroup) {
                    for (index in 0 until view.childCount) {
                        val child = view.getChildAt(index)
                        if (child.visibility == View.VISIBLE &&
                            child.height >= originalContentHeight - 4f * resources.displayMetrics.density &&
                            child.height <= view.height
                        ) extendContent(child)
                    }
                }
            }
            val compact = compactNestedRow && row === compactStatusRow
            if (!compact && (extraHeight > 0 || contourIntegratedIndicators)) extendContent(row)
        }
        if (contourIntegratedIndicators) {
            updateLedConstraintTop()
            rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.updateRows(row)
        } else {
            // Keep the existing vertical alignment when the contour LEDs are not active.
            for (index in 0 until row.childCount) {
                val child = row.getChildAt(index)
                if (child.visibility == View.VISIBLE && child.height < row.height) {
                    child.offsetTopAndBottom(row.height - row.paddingBottom - child.bottom)
                }
            }
            onLedGeometryChanged?.invoke()
        }
    }

    private fun updateLedConstraintTop() {
        val indicator = indicatorView
        val row = rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.bottomRow(this)
        val top = row?.top
        geometry.ledRowTop = top?.toFloat()
        geometry.ledRowRadius = row?.radius ?: 0f
        geometry.leftSurface = row?.left
        geometry.rightSurface = row?.right
        // Where the content above the bottom row ends: the free band up to there lies above its keys.
        geometry.ledContentAbove = top?.let { rowTop ->
            (0 until childCount).map(::getChildAt).filter {
                it !== indicatorView && it.visibility == View.VISIBLE && it.height > 0 && it.bottom <= rowTop
            }.maxOfOrNull { it.bottom }?.toFloat()
        } ?: 0f
        val chromeBottom = contentBottom
        geometry.prepare(width.toFloat(), chromeBottom.toFloat())
        if (!contourIntegratedIndicators || indicator == null) {
            onLedGeometryChanged?.invoke()
            return
        }
        val bounds = android.graphics.Rect(0, 0, indicator.width, indicator.height).also {
            offsetDescendantRectToMyCoords(indicator, it)
        }
        val calibration = geometry.calibration
        val arcTop = kotlin.math.floor(chromeBottom -
            maxOf(bottomCornerRadiiPx?.first ?: 0, bottomCornerRadiiPx?.second ?: 0) * calibration.size +
            calibration.shiftYPx).toInt()
        // The halo of a lit rail fades out past the rail's upper end. The strip gives it that room in
        // the free band above the row; the content above the row ends it, like a key in front of a light.
        // The strip clips its rails to its top padding, which therefore lies above the halo as well.
        val glowTop = geometry.ledGlowTop(width.toFloat(), chromeBottom.toFloat())
            ?.let { kotlin.math.floor(maxOf(it, geometry.ledContentAbove) - geometry.ledTopPadding).toInt() }
        val targetTop = minOf(top ?: arcTop, arcTop, glowTop ?: arcTop).coerceAtLeast(0)
        val targetHeight = chromeBottom - targetTop
        if (targetHeight > 0 && (indicator.height != targetHeight || bounds.top != targetTop ||
                bounds.bottom != chromeBottom || indicator.width != width)) {
            val parentTop = bounds.top - indicator.top
            indicator.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(targetHeight, MeasureSpec.EXACTLY))
            indicator.layout(indicator.left, targetTop - parentTop, indicator.left + width, chromeBottom - parentTop)
        }
        onLedGeometryChanged?.invoke()
    }

    // (left, right) display corner radii in px; null disables the outline clip.
    var bottomCornerRadiiPx: Pair<Int, Int>? = null
        set(value) {
            geometry.radii = value
            if (field == value) {
                applyBottomCornerClip()
                invalidate()
                requestLayout()
                return
            }
            field = value
            applyBottomCornerClip()
            requestLayout()
        }

    var fillDisplayCorners: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var surfaceView: View? = null
        set(value) {
            field = value
            requestLayout()
        }
    var softwareKeyboardModeActive: Boolean = false
        set(value) {
            if (field == value) return
            heightAnimator?.cancel()
            heightAnimator = null
            animatedHeight = null
            modeTransitionStartHeight = height.takeIf { isShown && it > 0 }
            field = value
            gravity = if (value) android.view.Gravity.TOP else android.view.Gravity.BOTTOM
            geometry.hardwareTopRounding = !value
            applyBottomCornerClip()
            requestLayout()
        }

    init {
        setChildrenDrawingOrderEnabled(true)
        gravity = android.view.Gravity.BOTTOM
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (contourShell.engaged) contourShell.drawOver(canvas)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        screenAwakeController.onTouchAction(event.actionMasked)
        if (contourShell.engaged) contourShell.dispatchTouch(event)?.let { return it }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val chromeWidth = width.toFloat()
            val chromeHeight = contentBottom.toFloat()
            val contourLeds = ledOnlyReservedHeightPx == null && geometry.ledsVisible
            ledTouchActive = contourLeds && geometry.ledTouchContains(chromeWidth, chromeHeight, event.x, event.y)
            // Rails beside an outer key reach the key through the regular dispatch below,
            // except beyond the display contour.
            if (contourLeds && !ledTouchActive &&
                geometry.ledBelongsToOuterKey(chromeWidth, chromeHeight, event.x, event.y) &&
                !geometry.contains(chromeWidth, chromeHeight, event.x, event.y)
            ) return false
        }
        if (ledTouchActive) {
            val indicator = indicatorView?.takeIf { it.visibility == View.VISIBLE } ?: return false
            val bounds = android.graphics.Rect(0, 0, indicator.width, indicator.height).also {
                offsetDescendantRectToMyCoords(indicator, it)
            }
            val local = MotionEvent.obtain(event).apply { offsetLocation(-bounds.left.toFloat(), -bounds.top.toFloat()) }
            val handled = try { indicator.dispatchTouchEvent(local) } finally { local.recycle() }
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) ledTouchActive = false
            return handled
        }
        return super.dispatchTouchEvent(event)
    }

    /** The panel identity may have changed: follow its default contour and its corner fallback. */
    fun onPanelIdentityChanged() {
        if (geometry.refreshPanelDefault()) {
            applyBottomCornerClip()
            requestLayout()
            invalidate()
        }
        androidx.core.view.ViewCompat.requestApplyInsets(this)
    }

    // Extend the shape above the view so even a bar shorter than the display
    // radius follows the original arc, rather than shrinking it to fit the bar.
    private fun applyBottomCornerClip() {
        geometry.prepare(width.toFloat(), contentBottom.toFloat())
        if (clipRevision == geometry.revision) return
        clipRevision = geometry.revision
        fun refresh(view: View) {
            view.invalidate()
            view.background?.invalidateSelf()
            if (view is ViewGroup) for (index in 0 until view.childCount) refresh(view.getChildAt(index))
        }
        refresh(this)
        val radii = bottomCornerRadiiPx
        val radius = radii?.let { maxOf(it.first, it.second) } ?: 0
        if (radius <= 0) {
            clipToOutline = false
            outlineProvider = ViewOutlineProvider.BACKGROUND
            return
        }
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val left = radii!!.first.coerceIn(0, view.width / 2).toFloat()
                val right = radii.second.coerceIn(0, view.width / 2).toFloat()
                val path = rocks.pkb.plektra.T2eCornerGeometry.path(
                    view.width.toFloat(), contentBottom.toFloat(), left, right,
                    geometry.calibration
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    outline.setPath(path)
                } else {
                    @Suppress("DEPRECATION")
                    outline.setConvexPath(path)
                }
            }
        }
        // draw() clips the content and paints the bottom extension behind it.
        clipToOutline = false
        invalidateOutline()
    }

    override fun onDetachedFromWindow() {
        heightAnimator?.cancel()
        heightAnimator = null
        animatedHeight = null
        modeTransitionStartHeight = null
        foldScope?.cancel()
        foldScope = null
        foldingFeatures = emptyList()
        rocks.pkb.plektra.T2eCornerCalibration.removePreviewListener(calibrationPreviewListener)
        screenAwakeController.release()
        super.onDetachedFromWindow()
    }

    /**
     * Whether the applied theme's guides glow. It decides the guides' painted width, so a change lays
     * the chrome out again; every measure hands it to the geometry and the contour shell, so painted
     * width and colours come from the same theme.
     */
    var ledGlow = true
        set(value) { if (field != value) { field = value; requestLayout() } }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        updateNestedStatusRow()
        geometry.ledGlow = ledGlow
        contourShell.ledGlow = ledGlow
        val contourReach = contourShell.beforeMeasure()
        val surface = surfaceView
        if (!softwareKeyboardModeActive || surface == null || surface.visibility == View.GONE) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            // Gravity is BOTTOM here, so the extra height opens above the first row.
            val target = measuredHeight + contourReach
            setMeasuredDimension(measuredWidth, animatedModeHeight(target))
            return
        }

        var totalChildHeight = 0
        var maxWidth = 0

        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility == View.GONE) continue
            measureChildWithMargins(
                child,
                widthMeasureSpec,
                0,
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                0
            )
            val params = child.layoutParams as MarginLayoutParams
            totalChildHeight += child.measuredHeight + params.topMargin + params.bottomMargin
            maxWidth = maxOf(maxWidth, child.measuredWidth + params.leftMargin + params.rightMargin)
        }

        val measuredWidth = resolveSize(maxWidth + paddingLeft + paddingRight, widthMeasureSpec)
        val desiredHeight = paddingTop + paddingBottom + totalChildHeight
        val windowHeightLimit = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) null
            else MeasureSpec.getSize(heightMeasureSpec)
        val heightLimit = listOfNotNull(
            foldHeightLimitPx(), windowHeightLimit,
            landscapeHeightLimitPx(desiredHeight - surface.measuredHeight)
        ).minOrNull()
        val targetHeight = minOf(desiredHeight, heightLimit ?: desiredHeight)
        val measuredHeight = animatedModeHeight(targetHeight).let { minOf(it, heightLimit ?: it) }
        // Measure keys at their final size; animate the viewport instead of squeezing rows.
        if (desiredHeight > targetHeight) {
            val reducedSurfaceHeight = (surface.measuredHeight - (desiredHeight - targetHeight)).coerceAtLeast(0)
            surface.measure(
                MeasureSpec.makeMeasureSpec(surface.measuredWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(reducedSurfaceHeight, MeasureSpec.EXACTLY)
            )
        }
        setMeasuredDimension(measuredWidth, measuredHeight)
    }

    private fun landscapeHeightLimitPx(fixedHeight: Int): Int? {
        if (resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE) return null
        val metrics = resources.displayMetrics
        // Reserve room above the entire IME, including bars and caption. Use the display
        // height so a shorter parent or a fold does not pay for the editor twice.
        val displayHeight = metrics.heightPixels
        if (displayHeight <= 0) return null
        val preferred = displayHeight - (144 * metrics.density).toInt()
        // On short screens trade some editor space for four rows of about 40 dp,
        // a smaller number row and their gaps. Keep at least 96 dp above the IME where possible.
        val comfortable = fixedHeight + (224 * metrics.density).toInt()
        val maximum = displayHeight - kotlin.math.ceil(96 * metrics.density).toInt()
        return maxOf(preferred, comfortable).coerceAtMost(maxOf(fixedHeight, maximum))
    }

    private fun animatedModeHeight(target: Int): Int {
        modeTransitionStartHeight?.let { start ->
            modeTransitionStartHeight = null
            if (start != target &&
                KeyboardMotionPolicy.animationsEnabled(context) &&
                android.animation.ValueAnimator.areAnimatorsEnabled()
            ) {
                animatedHeight = start
                heightAnimator = ValueAnimator.ofInt(start, target).apply {
                    duration = 180L
                    addUpdateListener {
                        animatedHeight = it.animatedValue as Int
                        if (it.animatedFraction == 1f) animatedHeight = null
                        requestLayout()
                    }
                    start()
                }
            } else animatedHeight = null
        }
        return animatedHeight ?: target
    }

    private fun foldHeightLimitPx(): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val unfoldedInnerDisplay = resources.configuration.smallestScreenWidthDp >= 600 &&
            context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_SENSOR_HINGE_ANGLE)
        if (foldingFeatures.isEmpty() && !unfoldedInnerDisplay) return null
        val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val windowLocation = IntArray(2)
        rootView.getLocationOnScreen(windowLocation)
        val horizontalFoldBottom = foldingFeatures
            .filter { it.orientation == FoldingFeature.Orientation.HORIZONTAL }
            .maxOfOrNull { it.bounds.bottom + windowLocation[1] - bounds.top }
        return FoldKeyboardHeightPolicy.limit(bounds.height(), horizontalFoldBottom)
    }

    override fun getChildDrawingOrder(childCount: Int, drawingPosition: Int): Int {
        val surfaceIndex = surfaceView
            ?.let(::indexOfChild)
            ?.takeIf { it in 0 until childCount }
            ?: return super.getChildDrawingOrder(childCount, drawingPosition)

        if (contourIntegratedIndicators) {
            return if (drawingPosition == childCount - 1) {
                surfaceIndex
            } else if (drawingPosition < surfaceIndex) {
                drawingPosition
            } else {
                drawingPosition + 1
            }
        }

        return if (drawingPosition == 0) {
            surfaceIndex
        } else {
            val shiftedPosition = drawingPosition - 1
            if (shiftedPosition < surfaceIndex) shiftedPosition else shiftedPosition + 1
        }
    }
}
