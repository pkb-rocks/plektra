package rocks.pkb.plektra.inputmethod.statusbar

import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Region
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.TextView
import androidx.core.widget.TextViewCompat
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingsManager

/** A row owns its outer edges; its renderers only supply themed surfaces. */
internal object KeyboardBarRowGeometry {
    data class CanvasSurface(val path: Path, val center: PointF, val ledShaped: Boolean)

    data class CanvasFrame(val geometry: rocks.pkb.plektra.inputmethod.KeyboardBarGeometry,
        val width: Float, val height: Float, val x: Float, val y: Float)

    fun canvasFrame(view: View, standalone: rocks.pkb.plektra.inputmethod.KeyboardBarGeometry): CanvasFrame {
        val chrome = rocks.pkb.plektra.inputmethod.bar.BarChrome.of(view)
        val (x, y) = originInChrome(view, chrome)
        val bar = chrome as? rocks.pkb.plektra.inputmethod.bar.BarChrome
        return CanvasFrame(bar?.geometry ?: standalone, chrome?.width?.toFloat() ?: view.width.toFloat(),
            bar?.contentBottom?.toFloat() ?: view.height.toFloat(), x, y)
    }

    /**
     * Where [view]'s own coordinates start in [chrome]: its parent's place in the window, which
     * includes the ancestors' transforms, plus the view's layout position. The view's own
     * transform is left out, because a view draws its background and content before it applies:
     * a rotated or scaled button keeps its surface. Zero without a chrome.
     */
    fun originInChrome(view: View, chrome: View?): Pair<Float, Float> {
        if (chrome == null) return 0f to 0f
        val parent = view.parent as? View
        val location = IntArray(2).also { parent?.getLocationInWindow(it) }
        val origin = IntArray(2).also(chrome::getLocationInWindow)
        return (location[0] + view.left - (parent?.scrollX ?: 0) - origin[0]).toFloat() to
            (location[1] + view.top - (parent?.scrollY ?: 0) - origin[1]).toFloat()
    }

    fun canvasSurface(view: View, bounds: RectF, radius: Float, left: Boolean, right: Boolean): CanvasSurface =
        canvasSurface(canvasFrame(view, rocks.pkb.plektra.inputmethod.KeyboardBarGeometry(view.context)), bounds, radius, left, right)

    fun canvasSurface(frame: CanvasFrame, bounds: RectF, radius: Float, left: Boolean, right: Boolean): CanvasSurface {
        val global = RectF(bounds).apply { offset(frame.x, frame.y) }
        val surface = frame.geometry.preparedSurface(frame.width, frame.height, global, radius, left, right)
        val path = Path(surface.path).apply { offset(-frame.x, -frame.y) }
        return CanvasSurface(path, PointF(surface.center.x - frame.x, surface.center.y - frame.y),
            frame.geometry.ownsLedSurface(global, left, right))
    }

    /** [suggestion]: a suggestion tile, not a key; as the corner's element it keeps a corner arc. */
    data class Style(val normal: Int, val pressed: Int, val radius: Float,
        val border: Int?, val borderWidth: Int, val flat: Drawable, val suggestion: Boolean = false)
    private data class Surface(
        var style: Style,
        var left: Boolean = false,
        var right: Boolean = false,
        var rowOwned: Boolean = false,
        val content: View,
        val padding: IntArray,
        var textSize: Float?,
        var placementKey: PlacementKey? = null,
        var autoSizeLayoutKey: List<Any?>? = null,
        var autoSizeMaxVerticalExtra: Int = 0,
        var autoSizeSettledTop: Int = 0,
        var autoSizeSettledBottom: Int = 0,
        val memberSizes: MutableMap<View, Float> = mutableMapOf(),
        var contentTransformed: Boolean = false,
        val scaleType: ImageView.ScaleType?,
        val imageMatrix: Matrix?
    )
    private data class Row(val surfaces: List<View>)
    private data class TrailingSurface(val view: View)

    fun bindTrailingSurface(parent: ViewGroup, control: View) {
        val current = parent.getTag(R.id.keyboard_bar_row_geometry) as? TrailingSurface
        if (current?.view !== control) parent.setTag(R.id.keyboard_bar_row_geometry, TrailingSurface(control))
    }
    data class CanvasRow(val top: Float, val bottom: Float, val radius: Float, val left: RectF, val right: RectF)

    /** The bottom key row a canvas keyboard such as the software keyboard bound on [view], if any. */
    fun canvasRow(view: View): CanvasRow? = view.getTag(R.id.keyboard_bar_canvas_geometry) as? CanvasRow

    fun bindCanvasRow(view: View, top: Float, bottom: Float, radius: Float,
                      left: RectF = RectF(0f, top, view.width / 10f, bottom),
                      right: RectF = RectF(view.width * 0.9f, top, view.width.toFloat(), bottom)) {
        view.setTag(R.id.keyboard_bar_canvas_geometry, CanvasRow(top, bottom, radius, RectF(left), RectF(right)))
    }

    fun setStyle(view: View, style: Style, fallbackLeft: Boolean = false, fallbackRight: Boolean = false,
                 content: View = view) {
        val surface = view.getTag(R.id.keyboard_bar_surface_geometry) as? Surface ?: Surface(
            style = style,
            content = content,
            padding = intArrayOf(content.paddingLeft, content.paddingTop, content.paddingRight, content.paddingBottom),
            textSize = (content as? TextView)?.textSize,
            scaleType = (content as? ImageView)?.scaleType,
            imageMatrix = (content as? ImageView)?.let { Matrix(it.imageMatrix) }
        ).also {
            view.addOnLayoutChangeListener { changed, _, _, _, _, _, _, _, _ ->
                (changed.getTag(R.id.keyboard_bar_surface_geometry) as? Surface)?.let { geometry ->
                    placeContent(changed, geometry)
                }
            }
            val listener = ViewTreeObserver.OnPreDrawListener {
                if (!view.isShown) return@OnPreDrawListener true
                (view.getTag(R.id.keyboard_bar_surface_geometry) as? Surface)?.let { geometry ->
                    drawSurface(view, geometry, force = false)
                    placeContent(view, geometry)
                }
                true
            }
            if (view.isAttachedToWindow) {
                view.viewTreeObserver.addOnPreDrawListener(listener)
            }
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(attached: View) {
                    attached.viewTreeObserver.addOnPreDrawListener(listener)
                }

                override fun onViewDetachedFromWindow(detached: View) {
                    detached.viewTreeObserver.removeOnPreDrawListener(listener)
                }
            })
        }
        val geometryChanged = surface.style.radius != style.radius || surface.style.borderWidth != style.borderWidth
        surface.style = style
        if (geometryChanged) view.requestLayout()
        if (!surface.rowOwned) { surface.left = fallbackLeft; surface.right = fallbackRight }
        view.setTag(R.id.keyboard_bar_surface_geometry, surface)
        drawSurface(view, surface)
        placeContent(view, surface)
    }

    fun setBasePadding(view: View, left: Int, top: Int, right: Int, bottom: Int) {
        val surface = view.getTag(R.id.keyboard_bar_surface_geometry) as? Surface
        if (surface == null) {
            if (view.paddingLeft != left || view.paddingTop != top ||
                view.paddingRight != right || view.paddingBottom != bottom) {
                view.setPadding(left, top, right, bottom)
            }
            return
        }
        if (surface.padding[0] == left && surface.padding[1] == top &&
            surface.padding[2] == right && surface.padding[3] == bottom) {
            return
        }
        surface.padding[0] = left
        surface.padding[1] = top
        surface.padding[2] = right
        surface.padding[3] = bottom
        surface.placementKey = null
        surface.autoSizeLayoutKey = null
        surface.autoSizeMaxVerticalExtra = 0
        placeContent(view, surface)
    }

    fun setBaseTextSize(view: TextView, textSizePx: Float) {
        val surface = view.getTag(R.id.keyboard_bar_surface_geometry) as? Surface
        if (surface == null) {
            if (!isAutoSizeEnabled(view) && view.textSize != textSizePx) {
                view.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
            }
            return
        }
        if (surface.textSize == textSizePx) {
            return
        }
        surface.textSize = textSizePx
        surface.placementKey = null
        surface.autoSizeLayoutKey = null
        surface.autoSizeMaxVerticalExtra = 0
        placeContent(view, surface)
    }

    fun surfaces(group: ViewGroup?): List<View> = buildList {
        fun collect(view: View) {
            if (view.visibility != View.VISIBLE) return
            if (view.getTag(R.id.keyboard_bar_surface_geometry) is Surface) add(view)
            else if (view is ViewGroup) for (index in 0 until view.childCount) collect(view.getChildAt(index))
        }
        group?.let(::collect)
    }

    fun style(view: View, normal: Int, pressed: Int, radius: Float, border: Int?, borderWidth: Int,
              content: View = view, left: Boolean = false, right: Boolean = false) {
        val flat = android.graphics.drawable.StateListDrawable().apply {
            fun shape(color: Int) = android.graphics.drawable.GradientDrawable().apply {
                setColor(color)
                cornerRadius = radius
                border?.let { setStroke(borderWidth, it) }
            }
            addState(intArrayOf(android.R.attr.state_pressed), shape(pressed))
            addState(intArrayOf(), shape(normal))
        }
        setStyle(view, Style(normal, pressed, radius, border, borderWidth, flat), left, right, content)
    }

    fun placeTrailingControl(view: View, rowHeight: Int, slots: Int = 10) {
        val width = (view.rootView.width.takeIf { it > 0 } ?: view.resources.displayMetrics.widthPixels) / slots
        val params = (view.layoutParams as? android.widget.FrameLayout.LayoutParams)
            ?: android.widget.FrameLayout.LayoutParams(width, rowHeight)
        if (params.width != width || params.height != rowHeight ||
            params.gravity != (android.view.Gravity.BOTTOM or android.view.Gravity.END) || params.bottomMargin != 0) {
            params.width = width
            params.height = rowHeight
            params.gravity = android.view.Gravity.BOTTOM or android.view.Gravity.END
            params.bottomMargin = 0
            view.layoutParams = params
        }
    }

    fun bind(row: ViewGroup, surfaces: List<View>) {
        if ((row.getTag(R.id.keyboard_bar_row_geometry) as? Row)?.surfaces == surfaces) return
        if (row.getTag(R.id.keyboard_bar_row_geometry) == null) {
            row.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update(row) }
        }
        row.setTag(R.id.keyboard_bar_row_geometry, Row(surfaces))
        surfaces.forEach { (it.getTag(R.id.keyboard_bar_surface_geometry) as? Surface)?.rowOwned = true }
        row.requestLayout()
    }

    fun updateRows(root: View) {
        if (root.visibility != View.VISIBLE) return
        if (root is ViewGroup) {
            update(root)
            for (index in 0 until root.childCount) updateRows(root.getChildAt(index))
        }
    }

    data class VisibleRow(val top: Int, val bottom: Int, val radius: Float,
        val left: rocks.pkb.plektra.inputmethod.KeyboardBarGeometry.OuterSurface?,
        val right: rocks.pkb.plektra.inputmethod.KeyboardBarGeometry.OuterSurface?)

    fun bottomRowRadius(chrome: rocks.pkb.plektra.inputmethod.ImeChromeLayout): Float? = bottomRow(chrome)?.radius

    fun bottomRowTop(chrome: rocks.pkb.plektra.inputmethod.ImeChromeLayout): Int? = bottomRow(chrome)?.top

    fun bottomRow(chrome: rocks.pkb.plektra.inputmethod.ImeChromeLayout): VisibleRow? {
        var lowest: VisibleRow? = null
        val trailing = ArrayList<View>()
        fun visit(view: View) {
            if (view.visibility != View.VISIBLE) return
            (view.getTag(R.id.keyboard_bar_row_geometry) as? TrailingSurface)?.view?.let {
                if (it.visibility == View.VISIBLE && it.width > 0) trailing += it
            }
            val canvasRow = view.getTag(R.id.keyboard_bar_canvas_geometry) as? CanvasRow
            val row = view.getTag(R.id.keyboard_bar_row_geometry) as? Row
            if (canvasRow != null || row != null) {
                val bounds = Rect(0, 0, view.width, view.height).also { chrome.offsetDescendantRectToMyCoords(view, it) }
                fun canvasSurface(rect: RectF) = rocks.pkb.plektra.inputmethod.KeyboardBarGeometry.OuterSurface(
                    RectF(rect).apply { offset(bounds.left.toFloat(), bounds.top.toFloat()) }, canvasRow!!.radius)
                val surfaces = row?.surfaces.orEmpty().filter { it.visibility == View.VISIBLE && it.width > 0 }.mapNotNull {
                    val style = (it.getTag(R.id.keyboard_bar_surface_geometry) as? Surface)?.style ?: return@mapNotNull null
                    val rect = Rect(0, 0, it.width, it.height).also { rect -> chrome.offsetDescendantRectToMyCoords(it, rect) }
                    rocks.pkb.plektra.inputmethod.KeyboardBarGeometry.OuterSurface(RectF(rect), style.radius, style.borderWidth / 2f,
                        style.suggestion, it)
                }.sortedBy { it.bounds.left }
                val candidate = if (canvasRow != null) VisibleRow(bounds.top + canvasRow.top.toInt(),
                    bounds.top + canvasRow.bottom.toInt(), canvasRow.radius,
                    canvasSurface(canvasRow.left), canvasSurface(canvasRow.right))
                else VisibleRow(bounds.top + view.paddingTop, bounds.bottom,
                    surfaces.firstOrNull()?.radius ?: 0f,
                    surfaces.firstOrNull()?.takeIf { it.bounds.left <= chrome.paddingLeft + 3f * chrome.resources.displayMetrics.density },
                    surfaces.lastOrNull()?.takeIf { it.bounds.right >= chrome.width - chrome.paddingRight - 3f * chrome.resources.displayMetrics.density })
                if (lowest == null || candidate.bottom >= lowest!!.bottom - 1) lowest = candidate
            }
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))
        }
        for (index in 0 until chrome.childCount) visit(chrome.getChildAt(index))
        for (control in trailing) {
            val style = (control.getTag(R.id.keyboard_bar_surface_geometry) as? Surface)?.style ?: continue
            val bounds = Rect(0, 0, control.width, control.height).also { chrome.offsetDescendantRectToMyCoords(control, it) }
            if (bounds.right < chrome.width - chrome.paddingRight - 3f * chrome.resources.displayMetrics.density ||
                lowest != null && kotlin.math.abs(bounds.bottom - lowest!!.bottom) > 1) continue
            val owner = rocks.pkb.plektra.inputmethod.KeyboardBarGeometry.OuterSurface(RectF(bounds), style.radius, style.borderWidth / 2f)
            lowest = lowest?.copy(top = minOf(lowest!!.top, bounds.top), right = owner)
                ?: VisibleRow(bounds.top, bounds.bottom, style.radius, null, owner)
        }
        return lowest
    }

    private fun update(row: ViewGroup) {
        val binding = row.getTag(R.id.keyboard_bar_row_geometry) as? Row ?: return
        if (row.width <= 0) return
        val visible = binding.surfaces.filter { it.visibility == View.VISIBLE && it.parent != null }.map { view ->
            view to Rect(0, 0, view.width, view.height).also { row.offsetDescendantRectToMyCoords(view, it) }
        }.filter { it.second.width() > 0 }
        val first = visible.minByOrNull { it.second.left }
        val last = visible.maxByOrNull { it.second.right }
        val tolerance = 3f * row.resources.displayMetrics.density
        visible.forEach { (view, bounds) ->
            val surface = view.getTag(R.id.keyboard_bar_surface_geometry) as? Surface ?: return@forEach
            val left = view === first?.first && bounds.left <= row.paddingLeft + tolerance
            val right = view === last?.first && bounds.right >= row.width - row.paddingRight - tolerance
            if (surface.left != left || surface.right != right) {
                surface.left = left; surface.right = right
                drawSurface(view, surface)
            }
            placeContent(view, surface)
        }
    }

    private fun drawSurface(view: View, surface: Surface, force: Boolean = true) {
        val style = surface.style
        // A shell with its own key look paints every surface, and a shell may shape single surfaces;
        // otherwise only edge surfaces follow the contour.
        val shell = (rocks.pkb.plektra.inputmethod.bar.BarChrome.of(view) as? rocks.pkb.plektra.inputmethod.bar.BarChrome)?.geometry
        val shellPainted = shell?.keyPainter != null || shell?.shapedSurfaces?.contains(view) == true
        val rounded = shellPainted || ((surface.left || surface.right) &&
            SettingsManager.getTitan2EliteRoundedCornerInsetsEnabled(view.context))
        val current = view.background as? CurvedCornerButtonDrawable
        if (rounded && current != null && current.leftEdge == surface.left && current.rightEdge == surface.right &&
            current.matchesStyle(style.radius, style.borderWidth)) {
            current.updateColors(style.normal, style.pressed, style.border)
            return
        }
        if (!force && !rounded && current == null) return
        surface.placementKey = null
        view.background = if (rounded) CurvedCornerButtonDrawable(
            view, style.normal, style.pressed, style.radius,
            style.border, style.borderWidth, surface.left, surface.right
        ) else style.flat
    }

    private data class PlacementKey(
        val contour: CurvedCornerButtonDrawable?, val revision: Pair<Long, Float>?,
        val width: Int, val height: Int, val content: Any
    )

    // These are compared on every pre-draw. Keep primitive dimensions unboxed
    // and avoid allocating individual bounds for missing compound drawables.
    private data class TextMetrics(
        val text: String?, val typeface: android.graphics.Typeface?, val fontPadding: Boolean,
        val autoSize: Boolean, val size: Float?, val maxSize: Int,
        val width: Int, val height: Int, val left: Int, val top: Int,
        val drawablePadding: Int, val drawables: List<Pair<Int?, Int?>>?
    )

    private fun placeContent(view: View, surface: Surface) {
        val content = surface.content
        val contour = view.background as? CurvedCornerButtonDrawable
        if (view.width <= 0 || view.height <= 0 || (contour == null && content !is TextView)) {
            restoreContent(content, surface)
            return
        }
        fun signature(member: View): Any = when (member) {
            is TextView -> {
                val autoSized = isAutoSizeEnabled(member)
                TextMetrics(
                    member.text?.toString(),
                    member.typeface,
                    member.includeFontPadding,
                    autoSized,
                    if (autoSized) member.textSize else surface.textSize,
                    if (autoSized) TextViewCompat.getAutoSizeMaxTextSize(member) else 0,
                    member.width,
                    member.height,
                    member.left,
                    member.top,
                    member.compoundDrawablePadding,
                    member.compoundDrawables.takeIf { icons -> icons.any { it != null } }
                        ?.map { it?.intrinsicWidth to it?.intrinsicHeight }
                )
            }
            is ImageView -> listOf(member.drawable?.intrinsicWidth, member.drawable?.intrinsicHeight,
                member.width, member.height, member.left, member.top)
            is ViewGroup -> List(member.childCount) { signature(member.getChildAt(it)) }
            else -> listOf(member.width, member.height)
        }
        val key = PlacementKey(contour, contour?.placementRevision(), view.width, view.height, signature(content))
        if (surface.placementKey == key) return
        surface.placementKey = key
        if (content is ViewGroup && contour != null) {
            placeGroup(view, content, contour, surface)
            return
        }
        when (content) {
            is ImageView -> {
                val drawable = content.drawable?.takeIf { it.intrinsicWidth > 0 && it.intrinsicHeight > 0 } ?: return
                val availableWidth = (content.width - surface.padding[0] - surface.padding[2]).coerceAtLeast(1)
                val availableHeight = (content.height - surface.padding[1] - surface.padding[3]).coerceAtLeast(1)
                val baseScaleRatio = when (surface.scaleType) {
                    ImageView.ScaleType.CENTER_INSIDE -> minOf(1f, availableWidth.toFloat() / drawable.intrinsicWidth, availableHeight.toFloat() / drawable.intrinsicHeight)
                    ImageView.ScaleType.FIT_CENTER, ImageView.ScaleType.FIT_START, ImageView.ScaleType.FIT_END ->
                        minOf(availableWidth.toFloat() / drawable.intrinsicWidth, availableHeight.toFloat() / drawable.intrinsicHeight)
                    else -> 1f
                }
                val contentWidth = drawable.intrinsicWidth * baseScaleRatio
                val contentHeight = drawable.intrinsicHeight * baseScaleRatio
                val preferredX = view.width / 2f
                val preferredY = view.height / 2f
                val placement = contour?.contentCenter(
                    contentWidth.coerceAtMost(view.width.toFloat()),
                    contentHeight.coerceAtMost(view.height.toFloat()),
                    preferredX,
                    preferredY,
                    contour.leftEdge
                ) ?: CurvedCornerButtonDrawable.ContentPlacement(preferredX, preferredY, 1f)
                val scale = baseScaleRatio * placement.scale
                val scaleTypeNeedsUpdate = content.scaleType != ImageView.ScaleType.MATRIX
                if (scaleTypeNeedsUpdate && deferLayoutMutationIfInLayout(view, content, surface)) {
                    return
                }
                if (scaleTypeNeedsUpdate) {
                    content.scaleType = ImageView.ScaleType.MATRIX
                }
                val matrix = Matrix().apply {
                    setScale(scale, scale)
                    postTranslate(
                        placement.x - drawable.intrinsicWidth * scale / 2f - content.paddingLeft - content.left.takeIf { content !== view }.orZero(),
                        placement.y - drawable.intrinsicHeight * scale / 2f - content.paddingTop - content.top.takeIf { content !== view }.orZero()
                    )
                }
                if (content.imageMatrix != matrix) content.imageMatrix = matrix
            }
            is TextView -> {
                val text = content.text?.toString().orEmpty()
                val autoSizedText = isAutoSizeEnabled(content)
                val rawBaseTextSize = if (autoSizedText) {
                    TextViewCompat.getAutoSizeMaxTextSize(content).takeIf { it > 0 }?.toFloat() ?: content.textSize
                } else {
                    surface.textSize ?: content.textSize
                }
                // Cap the baseline-anchor size to the vertical space available in this slot so
                // height-constrained auto-size slots anchor to what an unshrunk word actually gets.
                val availableBaseHeight = (view.height - surface.padding[1] - surface.padding[3]).coerceAtLeast(1).toFloat()
                val rawBaseMetrics = TextPaint(content.paint).apply { textSize = rawBaseTextSize }.fontMetrics
                val rawBaseUpper = if (content.includeFontPadding) rawBaseMetrics.top else rawBaseMetrics.ascent
                val rawBaseLower = if (content.includeFontPadding) rawBaseMetrics.bottom else rawBaseMetrics.descent
                val rawBaseLineHeight = (rawBaseLower - rawBaseUpper).coerceAtLeast(1f)
                val anchorTextSize = if (autoSizedText && rawBaseLineHeight > availableBaseHeight) {
                    (rawBaseTextSize * (availableBaseHeight / rawBaseLineHeight))
                        .coerceAtLeast(TextViewCompat.getAutoSizeMinTextSize(content).takeIf { it > 0 }?.toFloat() ?: 1f)
                } else {
                    rawBaseTextSize
                }
                val anchorPaint = TextPaint(content.paint).apply { textSize = anchorTextSize }
                val anchorMetrics = anchorPaint.fontMetrics
                val anchorOpticalRef = verticalOpticalReference(anchorPaint, anchorMetrics)
                val anchoredBaselineY = (view.height + surface.padding[1] - surface.padding[3]) / 2f - anchorOpticalRef.centerY
                val preferredX = view.width / 2f

                // Horizontal contour adjustment depends only on slot geometry, contour, and anchored vertical band.
                var left: Int
                var right: Int
                val effectiveTextSize: Float
                var pendingTextSize: Float? = null
                if (contour != null) {
                    val bandTop = anchoredBaselineY + anchorMetrics.ascent
                    val bandBottom = anchoredBaselineY + anchorMetrics.descent
                    val span = contour.horizontalSpan(bandTop, bandBottom)
                    if (span != null) {
                        val (safeLeft, safeRight) = span
                        left = maxOf(surface.padding[0], kotlin.math.ceil(safeLeft).toInt())
                        right = maxOf(surface.padding[2], kotlin.math.ceil(view.width - safeRight).toInt())
                    } else {
                        val dx = contour.visibleCenter().x - preferredX
                        left = surface.padding[0] + kotlin.math.round(2f * dx.coerceAtLeast(0f)).toInt()
                        right = surface.padding[2] + kotlin.math.round(-2f * dx.coerceAtMost(0f)).toInt()
                    }
                    if (left + right > view.width) {
                        val excess = left + right - view.width
                        val trimLeft = minOf(left, excess / 2)
                        left -= trimLeft
                        right = (right - (excess - trimLeft)).coerceAtLeast(0)
                    }
                    if (autoSizedText) {
                        effectiveTextSize = content.textSize
                    } else {
                        val scale = if (text.isEmpty()) {
                            1f
                        } else {
                            val basePaint = TextPaint(content.paint).apply { textSize = rawBaseTextSize }
                            val textWidth = basePaint.measureText(text)
                            val drawables = content.compoundDrawables.filterNotNull()
                            val drawableWidth = drawables.sumOf { it.intrinsicWidth.coerceAtLeast(0) }.toFloat() +
                                if (textWidth > 0f && drawables.isNotEmpty()) content.compoundDrawablePadding.toFloat() else 0f
                            val totalWidth = textWidth + drawableWidth
                            val safeWidth = (view.width - left - right).coerceAtLeast(1).toFloat()
                            if (totalWidth > safeWidth) {
                                (safeWidth / totalWidth).coerceIn(contour.minimumContentScale(), 1f)
                            } else {
                                1f
                            }
                        }
                        val target = rawBaseTextSize * scale
                        if (content.textSize != target) {
                            pendingTextSize = target
                        }
                        effectiveTextSize = target
                    }
                } else {
                    left = surface.padding[0]
                    right = surface.padding[2]
                    if (autoSizedText) {
                        effectiveTextSize = content.textSize
                    } else {
                        val target = surface.textSize ?: content.textSize
                        if (content.textSize != target) {
                            pendingTextSize = target
                        }
                        effectiveTextSize = target
                    }
                }

                // Anchor the baseline of scaled-down words to the exact integer TextView baseline
                // of an unshrunk word at anchorTextSize (mixed (capHeight + xHeight)/4 reference).
                val anchorMetricsInt = anchorPaint.fontMetricsInt
                val anchorLineTop = if (content.includeFontPadding) anchorMetricsInt.top else anchorMetricsInt.ascent
                val anchorLineBottom = if (content.includeFontPadding) anchorMetricsInt.bottom else anchorMetricsInt.descent
                val anchorShift = kotlin.math.round(
                    2f * ((anchorLineTop + anchorLineBottom) / 2f - anchorOpticalRef.centerY)
                ).toInt()
                val (anchorTop, anchorBottom) = splitVerticalPadding(surface.padding[1], surface.padding[3], anchorShift)
                val targetBaseline = textViewBaseline(view.height, anchorTop, anchorBottom, anchorLineTop, anchorLineBottom)

                var top: Int
                var bottom: Int
                if (effectiveTextSize == anchorTextSize) {
                    top = anchorTop
                    bottom = anchorBottom
                } else {
                    val effectivePaint = TextPaint(content.paint).apply { textSize = effectiveTextSize }
                    val effectiveMetricsInt = effectivePaint.fontMetricsInt
                    val effectiveLineTop = if (content.includeFontPadding) effectiveMetricsInt.top else effectiveMetricsInt.ascent
                    val effectiveLineBottom = if (content.includeFontPadding) effectiveMetricsInt.bottom else effectiveMetricsInt.descent
                    val initialShift = kotlin.math.round(
                        2f * ((effectiveLineTop + effectiveLineBottom) / 2f - anchorOpticalRef.centerY)
                    ).toInt()
                    var chosenTop = anchorTop
                    var chosenBottom = anchorBottom
                    var matched = false
                    for (delta in intArrayOf(0, 1, -1, 2, -2)) {
                        val (candTop, candBottom) = splitVerticalPadding(
                            surface.padding[1], surface.padding[3], initialShift + delta
                        )
                        if (textViewBaseline(view.height, candTop, candBottom, effectiveLineTop, effectiveLineBottom) == targetBaseline) {
                            chosenTop = candTop
                            chosenBottom = candBottom
                            matched = true
                            break
                        }
                    }
                    if (!matched) {
                        val (fallbackTop, fallbackBottom) = splitVerticalPadding(surface.padding[1], surface.padding[3], initialShift)
                        chosenTop = fallbackTop
                        chosenBottom = fallbackBottom
                    }
                    top = chosenTop
                    bottom = chosenBottom
                }

                if (autoSizedText) {
                    val layoutKey = listOf(
                        contour, contour?.placementRevision(), view.width, view.height,
                        text, content.typeface, content.includeFontPadding,
                        TextViewCompat.getAutoSizeMaxTextSize(content), content.textScaleX,
                        surface.padding[0], surface.padding[1], surface.padding[2], surface.padding[3]
                    )
                    val extraVertical = (top + bottom) - (surface.padding[1] + surface.padding[3])
                    if (surface.autoSizeLayoutKey != layoutKey) {
                        surface.autoSizeLayoutKey = layoutKey
                        surface.autoSizeMaxVerticalExtra = extraVertical
                        surface.autoSizeSettledTop = top
                        surface.autoSizeSettledBottom = bottom
                    } else if (extraVertical < surface.autoSizeMaxVerticalExtra) {
                        top = surface.autoSizeSettledTop
                        bottom = surface.autoSizeSettledBottom
                    } else if (extraVertical > surface.autoSizeMaxVerticalExtra) {
                        surface.autoSizeMaxVerticalExtra = extraVertical
                        surface.autoSizeSettledTop = top
                        surface.autoSizeSettledBottom = bottom
                    }
                } else {
                    surface.autoSizeLayoutKey = null
                    surface.autoSizeMaxVerticalExtra = 0
                }

                val paddingNeedsUpdate = content.paddingLeft != left || content.paddingTop != top ||
                    content.paddingRight != right || content.paddingBottom != bottom
                if ((pendingTextSize != null || paddingNeedsUpdate) &&
                    deferLayoutMutationIfInLayout(view, content, surface)) {
                    return
                }
                pendingTextSize?.let { content.setTextSize(TypedValue.COMPLEX_UNIT_PX, it) }
                if (paddingNeedsUpdate) {
                    content.setPadding(left, top, right, bottom)
                }
            }
        }
    }

    private fun placeGroup(owner: View, group: ViewGroup, contour: CurvedCornerButtonDrawable, surface: Surface) {
        val groupPaddingNeedsUpdate = group.paddingLeft != surface.padding[0] || group.paddingTop != surface.padding[1] ||
            group.paddingRight != surface.padding[2] || group.paddingBottom != surface.padding[3]
        if (groupPaddingNeedsUpdate && !deferLayoutMutationIfInLayout(owner, group, surface)) {
            group.setPadding(surface.padding[0], surface.padding[1], surface.padding[2], surface.padding[3])
        }
        surface.contentTransformed = true
        val obstacles = ArrayList<RectF>()
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index)
            if (child.visibility != View.VISIBLE) continue
            val text = (child as? TextView)?.text?.toString() ?: continue
            if (text.isEmpty()) continue
            val baseSize = if (isAutoSizeEnabled(child)) {
                child.textSize
            } else {
                surface.memberSizes.getOrPut(child) { child.textSize }
            }
            val paint = TextPaint(child.paint).apply { textSize = baseSize }
            val ink = Rect().also { paint.getTextBounds(text, 0, text.length, it) }
            val metrics = paint.fontMetrics
            val opticalRef = verticalOpticalReference(paint, metrics)
            val advance = paint.measureText(text)
            val horizontal = child.gravity and android.view.Gravity.HORIZONTAL_GRAVITY_MASK
            val vertical = child.gravity and android.view.Gravity.VERTICAL_GRAVITY_MASK
            val startX = when (horizontal) {
                android.view.Gravity.RIGHT -> child.width - child.paddingRight - advance
                android.view.Gravity.CENTER_HORIZONTAL -> (child.width + child.paddingLeft - child.paddingRight - advance) / 2f
                else -> child.paddingLeft.toFloat()
            }
            val upper = if (child.includeFontPadding) metrics.top else metrics.ascent
            val lower = if (child.includeFontPadding) metrics.bottom else metrics.descent
            val baseline = when (vertical) {
                android.view.Gravity.BOTTOM -> child.height - child.paddingBottom - lower
                android.view.Gravity.CENTER_VERTICAL -> (child.height + child.paddingTop - child.paddingBottom - upper - lower) / 2f
                else -> child.paddingTop - upper
            }
            val inkX = startX + ink.exactCenterX()
            val refCenterY = opticalRef.centerY
            val refHalfHeight = opticalRef.height / 2f
            val inkY = baseline + refCenterY
            val offsetX = group.left + child.left
            val offsetY = group.top + child.top
            val preferred = if (index == 0) contour.visibleCenter() else PointF(offsetX + inkX, offsetY + inkY)
            // Keep actual glyph ascenders/descenders (e.g. ',', '_', 'g') clear of the rounded edge.
            val topExtent = maxOf(refHalfHeight, (refCenterY - ink.top).coerceAtLeast(0f))
            val bottomExtent = maxOf(refHalfHeight, (ink.bottom - refCenterY).coerceAtLeast(0f))
            val fitHeight = 2f * maxOf(topExtent, bottomExtent)
            val placement = contour.fitContentAt(ink.width().toFloat(), fitHeight, preferred, obstacles)
            child.pivotX = inkX; child.pivotY = inkY
            child.scaleX = placement.scale; child.scaleY = placement.scale
            child.translationX = placement.x - offsetX - inkX
            child.translationY = placement.y - offsetY - inkY
            val actualTop = placement.y + minOf(-refHalfHeight, ink.top - refCenterY) * placement.scale
            val actualBottom = placement.y + maxOf(refHalfHeight, ink.bottom - refCenterY) * placement.scale
            obstacles += RectF(
                placement.x - ink.width() * placement.scale / 2f,
                actualTop,
                placement.x + ink.width() * placement.scale / 2f,
                actualBottom
            ).apply {
                inset(-owner.resources.displayMetrics.density, -owner.resources.displayMetrics.density)
            }
        }
    }

    private data class VerticalOpticalReference(val centerY: Float, val height: Float)

    private fun verticalOpticalReference(
        paint: TextPaint,
        metrics: android.graphics.Paint.FontMetrics
    ): VerticalOpticalReference {
        val capBounds = Rect().also { paint.getTextBounds(CAP_REFERENCE, 0, CAP_REFERENCE.length, it) }
        val xBounds = Rect().also { paint.getTextBounds(X_HEIGHT_REFERENCE, 0, X_HEIGHT_REFERENCE.length, it) }
        val capHeight = capBounds.height().toFloat()
        val xHeight = xBounds.height().toFloat()
        if (capHeight > 0f && xHeight > 0f) {
            return VerticalOpticalReference(
                centerY = -(capHeight + xHeight) / 4f,
                height = capHeight
            )
        }
        if (capHeight > 0f) {
            return VerticalOpticalReference(centerY = capBounds.exactCenterY(), height = capHeight)
        }
        val fallbackHeight = (metrics.descent - metrics.ascent).coerceAtLeast(1f)
        return VerticalOpticalReference(centerY = (metrics.ascent + metrics.descent) / 2f, height = fallbackHeight)
    }

    private fun splitVerticalPadding(baseTop: Int, baseBottom: Int, shift: Int): Pair<Int, Int> =
        if (shift >= 0) {
            val take = minOf(baseBottom, shift / 2)
            (baseTop + (shift - take)) to (baseBottom - take)
        } else {
            val up = -shift
            val take = minOf(baseTop, up / 2)
            (baseTop - take) to (baseBottom + (up - take))
        }

    private fun textViewBaseline(height: Int, top: Int, bottom: Int, lineTop: Int, lineBottom: Int): Int {
        val boxHeight = height - top - bottom
        val textHeight = lineBottom - lineTop
        return top + ((boxHeight - textHeight) shr 1) - lineTop
    }

    private fun isAutoSizeEnabled(view: TextView): Boolean =
        TextViewCompat.getAutoSizeTextType(view) != TextViewCompat.AUTO_SIZE_TEXT_TYPE_NONE

    private const val CAP_REFERENCE = "H"
    private const val X_HEIGHT_REFERENCE = "x"

    private fun Int?.orZero(): Int = this ?: 0

    // isInLayout implies the view is attached to a window, so the registered OnPreDrawListener
    // will re-run placeContent right after performLayout() finishes (with placementKey cleared).
    private fun deferLayoutMutationIfInLayout(view: View, content: View, surface: Surface): Boolean {
        if (!view.isInLayout && !content.isInLayout) return false
        surface.placementKey = null
        return true
    }

    private fun restoreContent(view: View, surface: Surface) {
        surface.placementKey = null
        surface.autoSizeLayoutKey = null
        surface.autoSizeMaxVerticalExtra = 0
        if (view is ViewGroup && surface.contentTransformed) {
            for (index in 0 until view.childCount) {
                view.getChildAt(index).apply { translationX = 0f; translationY = 0f; scaleX = 1f; scaleY = 1f }
            }
            surface.contentTransformed = false
        }
        val paddingNeedsRestore = view.paddingLeft != surface.padding[0] || view.paddingTop != surface.padding[1] ||
            view.paddingRight != surface.padding[2] || view.paddingBottom != surface.padding[3]
        val baseTextSize = surface.textSize
        val textSizeNeedsRestore = view is TextView && !isAutoSizeEnabled(view) && baseTextSize != null && view.textSize != baseTextSize
        val scaleTypeNeedsRestore = view is ImageView && surface.scaleType != null && view.scaleType != surface.scaleType
        if (paddingNeedsRestore || textSizeNeedsRestore || scaleTypeNeedsRestore) {
            // isInLayout implies attached, so OnPreDrawListener will complete the restore after layout.
            if (view.isInLayout) return
            if (paddingNeedsRestore) {
                view.setPadding(surface.padding[0], surface.padding[1], surface.padding[2], surface.padding[3])
            }
            if (textSizeNeedsRestore) {
                (view as TextView).setTextSize(TypedValue.COMPLEX_UNIT_PX, baseTextSize!!)
            }
            if (scaleTypeNeedsRestore) {
                (view as ImageView).scaleType = surface.scaleType
            }
        }
        if (view is ImageView && surface.scaleType == ImageView.ScaleType.MATRIX) {
            surface.imageMatrix?.let { original ->
                if (view.imageMatrix != original) {
                    view.imageMatrix = Matrix(original)
                }
            }
        }
    }
}
