package rocks.pkb.plektra.inputmethod.bar

import android.animation.ValueAnimator
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Shader
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import rocks.pkb.plektra.R
import rocks.pkb.plektra.T2eCornerCalibration
import rocks.pkb.plektra.T2eCornerGeometry
import rocks.pkb.plektra.inputmethod.KeyboardBarGeometry
import rocks.pkb.plektra.inputmethod.StatusBarController
import rocks.pkb.plektra.inputmethod.statusbar.CurvedCornerButtonDrawable
import rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry
import rocks.pkb.plektra.inputmethod.ui.KeyboardThemeColors
import rocks.pkb.plektra.inputmethod.ui.LightGuidePainter
import rocks.pkb.plektra.inputmethod.ui.ModifierLedState
import kotlin.math.PI
import kotlin.math.roundToInt

/**
 * The Contour style of the keyboard bar: a runtime mode of the IME's chrome view (`ImeChromeLayout`)
 * that runs light guides around the outer keys. Switching it keeps the same view tree, so focus,
 * the input connection and open surfaces survive.
 *
 * While [engaged], one rule per phase, no phase feeds back into an earlier one:
 * - measure ([beforeMeasure]): the bottom row's inset below its keys follows from the calibrated
 *   display edge and is applied to that row; the light guide's reach above a row that is also
 *   the first one is returned as extra chrome height;
 * - layout ([afterLayout]): the contour model ([ContourSide]) is built from the outer keys' laid-out
 *   bounds, which is pure computation;
 * - draw ([drawOver]): light guides and quiet row details over the children; key surfaces come
 *   from [KeyboardBarGeometry.keyShapes] and [KeyboardBarGeometry.keyPainter]. LEDs are not views.
 * When not engaged, the chrome's established drawing runs unchanged.
 */
internal class ContourShell(private val host: ViewGroup, private val geometry: KeyboardBarGeometry) {

    /** A bar row that can end the chrome, with the hook that grows it below its keys. */
    class Row(val view: ViewGroup, val applyBottomInset: (Int) -> Unit)

    data class Segment(val state: ModifierLedState?, val left: Boolean, val arcSpan: Pair<Int, Int>?)

    internal class Snapshot(
        val key: List<Any?>,
        val keyBottom: Float,
        val leftKey: RectF,
        val rightKey: RectF,
        val leftRegion: Path?,
        val rightRegion: Path?,
        val displayClip: Path,
        val segments: List<Pair<Segment, Polyline>>,
        val segmentPaths: List<Path>,
        /** Chrome bounds of the suggestion tiles above the bottom row, left to right. */
        val suggestionTiles: List<RectF>,
        /** In [Mode.CORNERS]: the x where each display corner ends; keys yield only inside these. */
        val cornerZones: Pair<Float, Float>? = null,
        /** Keys and content in reach of the guides' glow; they hide it, as keys stand above the panel. */
        val occluders: Path? = null
    )

    /** What the contour draws, chosen by the controller from the chrome's state. */
    enum class Mode {
        /** A bar row ends the chrome: keys of equal height, light guides around the outer keys. */
        BAR,
        /** The software keyboard: its outer keys follow the corners; no light guides. */
        KEYS_ONLY,
        /** SYM, emoji and clipboard pages: all light guides in the corners, keys yield there only. */
        CORNERS,
        /** The LED-only strip: light guides without keys, in the rounded corners. */
        LEDS_ONLY
    }

    /**
     * Distance of the light guide's centreline from the display edge and from there to the keys.
     * Compact is the default; roomy keeps more distance.
     */
    enum class Spacing(val storageValue: String, val railInsetDp: Float, val keyGapDp: Float) {
        COMPACT("compact", 3.5f, 3.5f),
        ROOMY("roomy", 5f, 5f);

        companion object {
            fun fromStorage(value: String?) = values().firstOrNull { it.storageValue == value } ?: COMPACT
        }
    }

    /** Whether the contour bar draws the chrome; set by the controller from the mode matrix. */
    var engaged = false
        set(value) {
            if (field == value) return
            field = value
            if (!value) {
                rows.forEach { it.applyBottomInset(0) }
                appliedInsets.clear()
                snapshot = null
                unclipShadows(null)
                leaveCorners()
            }
            installHooks()
        }

    /** Rows that can end the chrome, top to bottom in child order. */
    var rows: List<Row> = emptyList()
    /** The suggestions row; its tiles are drawn without surfaces, with thin dividers, while above the bottom row. */
    var suggestionRow: ViewGroup? = null
    /** The suggestion tiles inside [suggestionRow]; other surfaces there, such as Slim buttons, keep their look. */
    var suggestionTiles: ViewGroup? = null
    var cornerRadii: Pair<Int, Int>? = null
        set(value) { if (field != value) { field = value; host.requestLayout() } }
    var theme: KeyboardThemeColors? = null
        set(value) { if (field != value) { field = value; host.invalidate() } }
    /**
     * Whether the active theme paints the guides with a glow, which decides their painted width and
     * so where they end and how tall the LED-only strip is. The chrome hands it over from the applied
     * theme before every measure (`ImeChromeLayout.ledGlow`), so a layout never uses a previous theme's.
     */
    var ledGlow = true
    var segments: List<Segment> = TITAN_2_ELITE
        set(value) {
            if (field == value) return
            field = value
            colors = IntArray(value.size) { UNSET }; targets = IntArray(value.size) { UNSET }
            animators.forEach { it?.cancel() }; animators = arrayOfNulls(value.size)
            snapshot = null
            host.requestLayout()
        }
    var ledsVisible = true
        set(value) { if (field != value) { field = value; host.invalidate(); updateAccessibilityAction() } }

    var mode = Mode.BAR
        set(value) {
            if (field == value) return
            field = value
            if (value != Mode.BAR) { rows.forEach { if (appliedInsets[it] != 0) it.applyBottomInset(0) }; appliedInsets.clear() }
            snapshot = null
            if (engaged) installHooks() else { host.requestLayout(); host.invalidate() }
        }
    var spacing = Spacing.COMPACT
        set(value) { if (field != value) { field = value; snapshot = null; appliedInsets.clear(); host.requestLayout(); host.invalidate() } }

    private val shapeProvider = KeyboardBarGeometry.KeyShapeProvider(::keyShape)
    private val surfacePainter = KeyboardBarGeometry.KeySurfacePainter(::paintKey)

    /** Key shapes while engaged; the key look only with light guides, so a canvas keyboard keeps its rows' look. */
    private fun installHooks() {
        updateAccessibilityAction()
        geometry.keyShapes = if (engaged && mode != Mode.LEDS_ONLY) shapeProvider else null
        geometry.keyPainter = if (engaged && mode == Mode.BAR) surfacePainter else null
        geometry.invalidateKeyShapes()
        refreshSurfaces(host)
        host.requestLayout()
        host.invalidate()
    }
    var onLedLongPress: (() -> Unit)? = null
        set(value) { field = value; updateAccessibilityAction() }

    /** The importance the host had before the light guides' accessibility action; null while none is offered. */
    private var hostImportance: Int? = null

    /**
     * The light guides replace the LED strip view and its long click, so the host offers the same
     * long click to accessibility services while guides are drawn.
     */
    private fun updateAccessibilityAction() {
        val wanted = engaged && mode != Mode.KEYS_ONLY && ledsVisible && onLedLongPress != null
        if (wanted == (hostImportance != null)) return
        if (wanted) {
            hostImportance = host.importantForAccessibility
            if (host.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_AUTO)
                host.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            ViewCompat.replaceAccessibilityAction(host, AccessibilityActionCompat.ACTION_LONG_CLICK,
                context.getString(R.string.status_bar_button_minimal_ui_description)) { _, _ ->
                onLedLongPress?.invoke()
                true
            }
        } else {
            ViewCompat.replaceAccessibilityAction(host, AccessibilityActionCompat.ACTION_LONG_CLICK, null, null)
            host.importantForAccessibility = hostImportance!!
            hostImportance = null
        }
    }

    internal var snapshot: Snapshot? = null
        private set

    private val context = host.context
    private val density = host.resources.displayMetrics.density
    private val stroke get() = STROKE_DP * density
    private val lightGuide = LightGuidePainter()
    private val plainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private var colors = IntArray(segments.size) { UNSET }
    private var targets = IntArray(segments.size) { UNSET }
    private var animators = arrayOfNulls<ValueAnimator>(segments.size)
    private val appliedInsets = mutableMapOf<Row, Int>()
    /** Groups of the bottom row whose clipping the key shadows lift, with their original values. */
    private val unclipped = mutableMapOf<ViewGroup, Pair<Boolean, Boolean>>()
    /** Backgrounds the corners clip, with the background each view had before. */
    private val clipped = mutableMapOf<View, android.graphics.drawable.Drawable?>()

    /** A background drawn only inside [clip], the corner's key region in the view's coordinates; [key] tells clips apart. */
    private class CornerClip(drawable: android.graphics.drawable.Drawable, val clip: Path, val key: List<Any?>) :
        android.graphics.drawable.DrawableWrapper(drawable) {
        override fun draw(canvas: Canvas) {
            canvas.save()
            canvas.clipPath(clip)
            super.draw(canvas)
            canvas.restore()
        }
    }

    /**
     * Clips the background of each view of [clips] to its path, and gives every other clipped view
     * its background back, unless the view has set a new one meanwhile.
     */
    private fun clipBackgrounds(clips: Map<View, Pair<Path, List<Any?>>>) {
        for (view in clipped.keys.filter { it !in clips }) {
            val original = clipped.remove(view)
            if (view.background is CornerClip) view.background = original
        }
        for ((view, clip) in clips) {
            val current = view.background
            val original = if (current is CornerClip) current.drawable else current
            clipped[view] = original
            if (original != null && (current !is CornerClip || current.key != clip.second)) view.background = CornerClip(original, clip.first, clip.second)
        }
    }

    /** Content moved out of the light guides' way in the corners, with what it had before. */
    private val yielded = mutableMapOf<View, Original>()

    /** A view's transform; a null [pivot] is the default pivot at the view's centre. */
    private data class Transform(val pivot: Pair<Float, Float>?, val scaleX: Float, val scaleY: Float, val dx: Float, val dy: Float) {
        fun applyTo(view: View) {
            if (pivot == null) view.resetPivot() else { view.pivotX = pivot.first; view.pivotY = pivot.second }
            view.scaleX = scaleX; view.scaleY = scaleY
            view.translationX = dx; view.translationY = dy
        }

        /** [local], in [view]'s own coordinates, where this transform shows it, in [view]'s parent's coordinates offset by [origin]. */
        fun map(view: View, local: RectF, origin: RectF): RectF {
            val px = pivot?.first ?: (view.width / 2f)
            val py = pivot?.second ?: (view.height / 2f)
            fun x(v: Float) = origin.left + px + (v - px) * scaleX + dx
            fun y(v: Float) = origin.top + py + (v - py) * scaleY + dy
            return RectF(minOf(x(local.left), x(local.right)), minOf(y(local.top), y(local.bottom)),
                maxOf(x(local.left), x(local.right)), maxOf(y(local.top), y(local.bottom)))
        }

        companion object {
            fun of(view: View) = Transform(if (view.isPivotSet) view.pivotX to view.pivotY else null,
                view.scaleX, view.scaleY, view.translationX, view.translationY)
        }
    }

    /** What a moved view had before the contour moved it, to put back exactly. */
    private class Original(val transform: Transform, val scaleType: android.widget.ImageView.ScaleType?, val imageMatrix: android.graphics.Matrix?) {
        companion object {
            fun of(view: View) = Original(Transform.of(view), (view as? android.widget.ImageView)?.scaleType,
                (view as? android.widget.ImageView)?.let { android.graphics.Matrix(it.imageMatrix) })
        }
    }

    /**
     * A loose icon or label moved out of a guide's way. The view shifts by [dx], [dy] and takes its
     * touch area along at full size; an image's drawable may also shrink to [imageScale] about its
     * centre and shift by [imageDx], [imageDy] inside the view.
     */
    private data class ContentMove(val dx: Float, val dy: Float, val imageScale: Float = 1f, val imageDx: Float = 0f, val imageDy: Float = 0f)

    /** Applies [moves] on top of what each view had before, and puts every other view moved before back exactly. */
    private fun yieldContent(moves: Map<View, ContentMove>) {
        for (view in yielded.keys.filter { it !in moves }) restore(view, yielded.remove(view)!!)
        for ((view, move) in moves) {
            val original = yielded.getOrPut(view) { Original.of(view) }
            view.translationX = original.transform.dx + move.dx
            view.translationY = original.transform.dy + move.dy
            val image = view as? android.widget.ImageView ?: continue
            val drawable = image.drawable
            if (drawable == null || move.imageScale == 1f && move.imageDx == 0f && move.imageDy == 0f) { restoreImage(image, original); continue }
            val matrix = android.graphics.Matrix(original.imageMatrix)
            val drawn = RectF(0f, 0f, drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat()).also(matrix::mapRect)
            matrix.postScale(move.imageScale, move.imageScale, drawn.centerX(), drawn.centerY())
            matrix.postTranslate(move.imageDx / original.transform.scaleX, move.imageDy / original.transform.scaleY)
            if (image.scaleType != android.widget.ImageView.ScaleType.MATRIX) image.scaleType = android.widget.ImageView.ScaleType.MATRIX
            if (image.imageMatrix != matrix) image.imageMatrix = matrix
        }
    }

    /** Puts back what the corner guides changed on the page: moved content and shaped keys. */
    private fun leaveCorners() {
        yieldContent(emptyMap())
        clipBackgrounds(emptyMap())
        releaseTaps()
        if (geometry.shapedSurfaces.isNotEmpty()) geometry.shapedSurfaces = emptySet()
    }

    private fun restore(view: View, original: Original) {
        original.transform.applyTo(view)
        (view as? android.widget.ImageView)?.let { restoreImage(it, original) }
    }

    private fun restoreImage(image: android.widget.ImageView, original: Original) {
        val type = original.scaleType ?: return
        if (image.scaleType == type && type != android.widget.ImageView.ScaleType.MATRIX) return
        image.scaleType = type
        // Setting the matrix lays the drawable out again now, so the image matrix is current at
        // once instead of after the next layout; for scale types other than MATRIX it only resets.
        image.imageMatrix = if (type == android.widget.ImageView.ScaleType.MATRIX) original.imageMatrix else null
    }

    /**
     * Lets the bottom row's key shadows run past the keys into the space below them: every group
     * inside [row] stops clipping its children. The chrome keeps its display clip, so nothing
     * leaves the display, and touch areas stay the views' bounds. Null restores all groups.
     */
    private fun unclipShadows(row: ViewGroup?) {
        val keep = mutableSetOf<ViewGroup>()
        fun visit(group: ViewGroup) {
            keep += group
            if (group !in unclipped) {
                unclipped[group] = group.clipChildren to group.clipToPadding
                group.clipChildren = false
                group.clipToPadding = false
            }
            for (index in 0 until group.childCount) (group.getChildAt(index) as? ViewGroup)?.let(::visit)
        }
        val before = unclipped.size
        row?.let(::visit)
        if (unclipped.size != before) host.invalidate()
        unclipped.keys.filter { it !in keep }.forEach { group ->
            val (children, padding) = unclipped.remove(group)!!
            group.clipChildren = children
            group.clipToPadding = padding
        }
    }

    // ------------------------------------------------------------------ measure and layout

    var bottomInsetPx = 0f
        set(value) {
            if (value == field) return
            field = value
            if (engaged) host.requestLayout()
        }

    private fun calibration() = T2eCornerCalibration.read(context).let {
        if (bottomInsetPx == 0f) it else it.copy(shiftYPx = it.shiftYPx - bottomInsetPx)
    }

    /** Distance of the calibrated display edge from the frame bottom along the bottom run. */
    private fun bottomEdgeInset(calibration: T2eCornerCalibration) = calibration.offsetPx - calibration.shiftYPx

    /** The row that ends the chrome: the last one in child order that shows keys. */
    private fun bottomRow(): Row? = rows.filter {
        it.view.visibility != View.GONE && it.view.parent === host && KeyboardBarRowGeometry.surfaces(it.view).isNotEmpty()
    }.maxByOrNull { host.indexOfChild(it.view) }

    /**
     * Applies the bottom row's inset before the chrome is measured and returns the extra height
     * the light guide needs above a bottom row that is also the first row.
     */
    fun beforeMeasure(): Int {
        if (!engaged) return 0
        if (mode == Mode.LEDS_ONLY) {
            // The guides climb the corners above the strip; the strip alone keeps the input region.
            val radii = cornerRadii ?: return 0
            val width = host.width.takeIf { it > 0 } ?: host.resources.displayMetrics.widthPixels
            return ledOnlyHeight(width.toFloat(), radii, calibration())
        }
        val bottom = if (mode == Mode.BAR) bottomRow() else null
        val inset = if (cornerRadii == null || bottom == null) 0 else
            ((bottomEdgeInset(calibration()) + (spacing.railInsetDp + spacing.keyGapDp) * density).roundToInt() - host.paddingBottom)
                .coerceAtLeast(0)
        for (row in rows) {
            val wanted = if (row === bottom) inset else 0
            if (appliedInsets[row] != wanted) { appliedInsets[row] = wanted; row.applyBottomInset(wanted) }
        }
        // A bottom row that is also the first row puts its top segments into the corners instead,
        // so the chrome needs no extra height above it.
        return 0
    }

    /**
     * The height the LED-only guides need, groove, round caps and full glow included. The guides
     * hang from the bottom edge, so they are laid out once at a probe height and measured.
     */
    private fun ledOnlyHeight(width: Float, radii: Pair<Int, Int>, calibration: T2eCornerCalibration): Int {
        val probe = maxOf(radii.first, radii.second) * calibration.size * 2f + 64f * density
        val top = guideLines(width, probe, radii, calibration, emptyList()).mapNotNull { it.second }
            .minOfOrNull { line -> line.points.minOf { it.y } }
            ?: return 0
        // A glow keeps a pixel margin to the strip's top; a plain guide starts at it.
        val above = if (!ledGlow) paintedReach() else paintedReach() + density
        return Math.ceil((probe - top + above).toDouble()).toInt()
    }

    /**
     * The surfaces of [group] that show. A layer that lies on top over the whole group with a
     * background of its own, such as the open burger menu over the Slim row, hides the surfaces
     * under it: then only its own count.
     */
    private fun shownSurfaces(group: ViewGroup): List<View> {
        var layer = group
        while (layer.childCount > 1) {
            val top = (layer.childCount - 1 downTo 0).map(layer::getChildAt).firstOrNull { it.visibility == View.VISIBLE && it.width > 0 }
            val background = top?.background
            val opaque = background != null && (background !is android.graphics.drawable.ColorDrawable || Color.alpha(background.color) > 0)
            // Full width; the row may be taller than the layer by the contour's lower inset.
            if (top !is ViewGroup || !opaque || top.width < layer.width - 1 || KeyboardBarRowGeometry.surfaces(top).isEmpty()) break
            layer = top
        }
        return KeyboardBarRowGeometry.surfaces(layer)
    }

    /** Half the width a guide is painted: the groove on glowing themes, the stroke otherwise. */
    private fun paintedHalf(): Float = if (!ledGlow) stroke / 2f else stroke * LightGuidePainter.GROOVE_SCALE / 2f

    /** How far a guide's paint reaches past its centreline: the glow's halo, otherwise half the stroke. */
    private fun paintedReach(): Float = if (!ledGlow) stroke / 2f else LightGuidePainter.reach(stroke)

    /**
     * Free space a segment above an outer key needs: key gap, half the groove and a pixel margin. It
     * keeps the groove's width for plain themes too, unlike [paintedHalf]: it decides where guides make
     * room for content, and the accepted renders keep that clearance for every theme.
     */
    private fun keyGapAbove(): Float = spacing.keyGapDp * density + stroke * LightGuidePainter.GROOVE_SCALE / 2f + density

    /** Whether [row] is also the first row: then every segment lives in the corner. */
    private fun isFirstRow(row: View): Boolean =
        (0 until host.childCount).map(host::getChildAt).firstOrNull { it.visibility == View.VISIBLE && it.height > 0 } === row

    fun afterLayout() {
        if (!engaged) return
        when (mode) {
            Mode.KEYS_ONLY -> { unclipShadows(null); leaveCorners(); buildCanvasKeys(); return }
            Mode.CORNERS, Mode.LEDS_ONLY -> { unclipShadows(null); buildCornerGuides(); return }
            Mode.BAR -> leaveCorners()
        }
        val radii = cornerRadii
        val row = bottomRow()?.view?.takeIf { it.visibility == View.VISIBLE }
        // Only the lowest keys meet the corners; multi-row surfaces such as SYM pages keep the rest.
        val keys = row?.let { group ->
            val all = shownSurfaces(group).filter { it.width > 0 && it.height > 0 }
                .map { view -> view to bounds(view) }
            val lowest = all.maxOfOrNull { it.second.bottom } ?: 0f
            all.filter { it.second.bottom >= lowest - 1f }.sortedBy { it.second.left }
        }.orEmpty()
        // The contour belongs to the row that actually ends the stack.
        val last = (host.childCount - 1 downTo 0).map(host::getChildAt).firstOrNull { it.visibility == View.VISIBLE && it.height > 0 }
        if (radii == null || keys.size < 2 || host.width == 0 || host.height == 0 || last !== row) {
            unclipShadows(null)
            if (snapshot != null) { snapshot = null; geometry.invalidateKeyShapes(); refreshSurfaces(host); host.invalidate() }
            return
        }
        unclipShadows(row)
        val (leftView, leftKey) = keys.first()
        val rightKey = keys.last().second
        val radius = (leftView.background as? CurvedCornerButtonDrawable)?.cornerRadius ?: 8f * density
        val calibration = calibration()
        val tiles = suggestionRow?.takeIf { it !== row && it.visibility == View.VISIBLE && it.height > 0 }?.let { group ->
            KeyboardBarRowGeometry.surfaces(suggestionTiles ?: group).filter { it.width > 0 }.map(::bounds).sortedBy { it.left }
        }.orEmpty()
        // The segments above the outer keys need free space there; a first row, or a button just
        // above an outer key (Slim buttons), moves them into the corners. Borderless suggestion
        // tiles leave that space free, as in the design.
        val reach = keyGapAbove()
        val obstacleSurfaces = (0 until host.childCount).map(host::getChildAt).filter { it !== row && it.visibility == View.VISIBLE }
            .flatMap { child -> (child as? ViewGroup)?.let(KeyboardBarRowGeometry::surfaces).orEmpty() }
            .filter { it.width > 0 && it.height > 0 }.map { it to bounds(it) }.filter { (_, candidate) -> tiles.none { it == candidate } }
        val obstacles = obstacleSurfaces.map { it.second }
        fun crowded(outer: RectF) = obstacles.any { it.left < outer.right && it.right > outer.left &&
            it.bottom > outer.top - reach && it.top < outer.top }
        val topInCorner = isFirstRow(row!!) || crowded(leftKey) || crowded(rightKey)
        // Everything the guides and the glow mask depend on: the keys and the obstacles above them too.
        val masked = keys.drop(1).dropLast(1).map { (view, rect) -> Occluder(rect, cornerRadius(view)) } +
            obstacleSurfaces.map { (view, rect) -> Occluder(rect, cornerRadius(view)) }
        val key = listOf(host.width, host.height, radii, calibration, keys.map { it.second }, radius, density, tiles, segments,
            spacing, topInCorner, obstacles, ledGlow, masked.map { it.radius })
        if (snapshot?.key == key) return

        val w = host.width.toFloat()
        val h = host.height.toFloat()
        val keyBottom = leftKey.bottom
        val room = (h - keyBottom - bottomEdgeInset(calibration)).coerceAtLeast(0f)
        val keyGap = (spacing.keyGapDp * density).coerceAtMost(room / 2f)
        val railInset = room - keyGap
        val groove = stroke * LightGuidePainter.GROOVE_SCALE
        // A guide's painted ends, round caps included, sit at the key's top and inner edge.
        val paintedHalf = paintedHalf()

        fun side(left: Boolean): ContourSide {
            val cornerRadius = (if (left) radii.first else radii.second).toFloat()
            val corner = (0..CORNER_STEPS).map { T2eCornerGeometry.point(cornerRadius, h, PI / 2 * it / CORNER_STEPS, calibration) }
            fun screen(x: Float, y: Float) = Pt((if (left) x else w - x) + calibration.shiftXPx, y + calibration.shiftYPx)
            val points = buildList {
                add(screen(corner.first().x, minOf(leftKey.top, corner.first().y) - 64f * density))
                corner.forEach { add(screen(it.x, it.y)) }
                add(screen(w / 2f, corner.last().y))
            }
            val bounds = if (left) leftKey else rightKey
            return ContourSide(Polyline(points), rightSide = !left, cornerEndIndex = corner.size, railInset = railInset,
                keyGap = keyGap, rowTop = bounds.top, innerX = if (left) bounds.right else bounds.left, filletRadius = radius)
        }

        val sides = mapOf(true to side(true), false to side(false))
        val units = segments.groupBy { it.left }.values.maxOf { side -> side.mapNotNull { it.arcSpan }.maxOfOrNull { it.first + it.second } ?: 1 }
        val (cornerSpans, cornerUnits) = cornerSpans()
        val lines = segments.groupBy { it.left }.flatMap { (left, list) ->
            val side = sides.getValue(left)
            val gap = JOINT_DP * density + groove
            // Room above the outer key: the guide frames it from its inner edge at the top to its
            // inner edge at the bottom. Otherwise it is a corner arc from the key's top height (or
            // the bar's top, which it does not grow for) down to where the corner flattens, so the
            // straight bottom edge stays free (docs/keyboard-bar-shell.md › LED design rules).
            if (topInCorner) {
                val bounds = if (left) leftKey else rightKey
                val start = side.railLengthAtY(maxOf(bounds.top, 0f) + paintedHalf)
                Polyline(side.rail.slice(start, side.flatEnd(FLAT_DEGREES, paintedHalf)))
                    .partition(cornerSpans.getValue(left), cornerUnits, gap, 0f).let(list::zip)
            } else side.cornerSegments(list.mapNotNull { it.arcSpan }, units, gap = gap, capClearance = paintedHalf).let(list::zip)
        }.sortedBy { segments.indexOf(it.first) }.map { (segment, line) -> segment to Polyline(line) }

        fun region(left: Boolean) = pathOf(sides.getValue(left).keyRegion(if (left) w * 2f else -w), close = true)
        val clip = T2eCornerGeometry.path(w, h, radii.first.toFloat(), radii.second.toFloat(), calibration)
        val leftRegion = region(true)
        val rightRegion = region(false)
        snapshot = Snapshot(key, keyBottom, leftKey, rightKey, leftRegion, rightRegion, clip,
            lines, lines.map { pathOf(it.second.points, close = false) }, tiles,
            occluders = occluders(listOf(Occluder(leftKey, radius, leftRegion), Occluder(rightKey, radius, rightRegion)) + masked, lines))
        geometry.invalidateKeyShapes()
        refreshSurfaces(host)
        host.invalidate()
    }

    /** The keys-only model for a canvas keyboard: outer keys concentric with the display corners. */
    private fun buildCanvasKeys() {
        val radii = cornerRadii
        val last = (host.childCount - 1 downTo 0).map(host::getChildAt).firstOrNull { it.visibility == View.VISIBLE && it.height > 0 }
        val keyboard = last?.let(::findCanvasRow)
        if (radii == null || keyboard == null || host.width == 0 || host.height == 0) {
            if (snapshot != null) { snapshot = null; geometry.invalidateKeyShapes(); refreshSurfaces(host); host.invalidate() }
            return
        }
        val (view, row) = keyboard
        val origin = Rect(0, 0, 0, 0).also { host.offsetDescendantRectToMyCoords(view, it) }
        val leftKey = RectF(row.left).apply { offset(origin.left.toFloat(), origin.top.toFloat()) }
        val rightKey = RectF(row.right).apply { offset(origin.left.toFloat(), origin.top.toFloat()) }
        val calibration = calibration()
        val key = listOf("keys", host.width, host.height, radii, calibration, leftKey, rightKey, row.radius, density)
        if (snapshot?.key == key) return
        val w = host.width.toFloat()
        val h = host.height.toFloat()
        val gap = (h - leftKey.bottom - bottomEdgeInset(calibration)).coerceAtLeast(0f)
        fun region(left: Boolean): Path {
            val cornerRadius = (if (left) radii.first else radii.second).toFloat()
            val corner = (0..CORNER_STEPS).map { T2eCornerGeometry.point(cornerRadius, h, PI / 2 * it / CORNER_STEPS, calibration) }
            fun screen(x: Float, y: Float) = Pt((if (left) x else w - x) + calibration.shiftXPx, y + calibration.shiftYPx)
            val bounds = if (left) leftKey else rightKey
            val points = buildList {
                add(screen(corner.first().x, minOf(bounds.top, corner.first().y) - 64f * density))
                corner.forEach { add(screen(it.x, it.y)) }
                add(screen(w / 2f, corner.last().y))
            }
            val side = ContourSide(Polyline(points), rightSide = !left, cornerEndIndex = corner.size, railInset = 0f,
                keyGap = gap, rowTop = bounds.top, innerX = if (left) bounds.right else bounds.left, filletRadius = row.radius)
            return pathOf(side.keyRegion(if (left) w * 2f else -w), close = true)
        }
        val clip = T2eCornerGeometry.path(w, h, radii.first.toFloat(), radii.second.toFloat(), calibration)
        snapshot = Snapshot(key, leftKey.bottom, leftKey, rightKey, region(true), region(false), clip,
            emptyList(), emptyList(), emptyList())
        geometry.invalidateKeyShapes()
        refreshSurfaces(host)
        host.invalidate()
    }

    /** The calibrated display edge of one side, from [above] down to the middle of the bottom. */
    private fun displayEdge(left: Boolean, radii: Pair<Int, Int>, calibration: T2eCornerCalibration, above: Float,
                            w: Float = host.width.toFloat(), h: Float = host.height.toFloat()): DisplayEdge {
        val cornerRadius = (if (left) radii.first else radii.second).toFloat()
        val corner = (0..CORNER_STEPS).map { T2eCornerGeometry.point(cornerRadius, h, PI / 2 * it / CORNER_STEPS, calibration) }
        fun screen(x: Float, y: Float) = Pt((if (left) x else w - x) + calibration.shiftXPx, y + calibration.shiftYPx)
        val points = buildList {
            add(screen(corner.first().x, minOf(above, corner.first().y) - 64f * density))
            corner.forEach { add(screen(it.x, it.y)) }
            add(screen(w / 2f, corner.last().y))
        }
        return DisplayEdge(Polyline(points), cornerEndIndex = corner.size, rightSide = !left)
    }

    /**
     * Segment spans when every segment lives in the corner: the piece above the outer key becomes
     * the corner's first unit, the others follow; both sides keep the same number of units.
     */
    private fun cornerSpans(): Pair<Map<Boolean, List<Pair<Int, Int>>>, Int> {
        val spans = segments.groupBy { it.left }.mapValues { (_, list) ->
            list.map { segment -> segment.arcSpan?.let { it.first + 1 to it.second } ?: (0 to 1) }
        }
        return spans to spans.values.maxOf { side -> side.maxOf { it.first + it.second } }
    }

    /**
     * Light guides without a bar row: SYM, emoji and clipboard pages ([Mode.CORNERS]: the guides in
     * the corners, the lowest keys yield there only) and the LED-only strip ([Mode.LEDS_ONLY]).
     */
    private fun buildCornerGuides() {
        val radii = cornerRadii
        if (radii == null || host.width == 0 || host.height == 0) {
            leaveCorners()
            if (snapshot != null) { snapshot = null; geometry.invalidateKeyShapes(); refreshSurfaces(host); host.invalidate() }
            return
        }
        val calibration = calibration()
        val corners = mode == Mode.CORNERS
        val w = host.width.toFloat()
        val h = host.height.toFloat()
        val groove = stroke * LightGuidePainter.GROOVE_SCALE
        val railInset = spacing.railInsetDp * density
        val keyGap = spacing.keyGapDp * density
        val edges = listOf(true, false).associateWith { displayEdge(it, radii, calibration, 0f) }
        val zones = edges.getValue(true).cornerInset(0f).points.last().x to edges.getValue(false).cornerInset(0f).points.last().x

        // The outermost key of the lowest row on each side yields to the guide through its shape. A
        // loose icon or label in the guide's way moves inside its cell, shrinking a little if it
        // must; everything else that shows content is an obstacle the guide stops in front of.
        val lowest = if (!corners) emptyList() else {
            val last = (host.childCount - 1 downTo 0).map(host::getChildAt).firstOrNull { it.visibility == View.VISIBLE && it.height > 0 }
            val all = (last as? ViewGroup)?.let(KeyboardBarRowGeometry::surfaces).orEmpty()
                .filter { it.width > 0 && it.height > 0 }.map { it to bounds(it) }
            val bottom = all.maxOfOrNull { it.second.bottom } ?: 0f
            all.filter { it.second.bottom >= bottom - 1f }.sortedBy { it.second.left }
        }
        // Every key of the lowest row that reaches into a corner takes the corner's shape there and
        // so yields to the guide; its bounds, and so its touch area, stay.
        val yielding = lowest.filter { it.second.left < zones.first || it.second.right > zones.second }
        val shapedKeys = yielding.map { it.first }.toSet()
        if (geometry.shapedSurfaces != shapedKeys) geometry.shapedSurfaces = shapedKeys
        val outerLeft = yielding.firstOrNull()?.takeIf { it.second.left < zones.first }
        val outerRight = yielding.lastOrNull()?.takeIf { it.second.right > zones.second }
        // The clearance from content keeps the groove's width for every theme, as [keyGapAbove] does.
        val band = keyGap + groove / 2f
        val rails = listOf(true, false).associateWith { edges.getValue(it).cornerInset(railInset) }
        // What the corner regions depend on.
        val key0 = listOf(mode, spacing, host.width, host.height, radii, calibration, density, segments, ledGlow)
        // The outer keys yield inside the corners: the region inside the corner, inset past the
        // guide, drops straight down where the corner ends.
        // The keys' region inside a corner: the corner inset past the guide, then a quarter circle
        // around the guide's end at the same distance, then straight down, so a key next to the
        // corner yields concentrically around the guide's round cap.
        fun region(left: Boolean): Path {
            val corner = edges.getValue(left).cornerInset(railInset + keyGap).points
            val end = edges.getValue(left).cornerInset(railInset).points.last()
            val inward = if (left) 1f else -1f
            val far = if (left) w * 2f else -w
            return pathOf(buildList {
                add(Pt(far, -4096f)); add(Pt(corner.first().x, -4096f))
                addAll(corner)
                for (step in 0..8) {
                    val angle = PI / 2 * step / 8
                    add(Pt(end.x + inward * keyGap * kotlin.math.sin(angle).toFloat(), end.y - keyGap * kotlin.math.cos(angle).toFloat()))
                }
                add(Pt(end.x + inward * keyGap, h + 4096f)); add(Pt(far, h + 4096f))
            }, close = true)
        }
        val regions = if (corners) mapOf(true to region(true), false to region(false)) else emptyMap()
        val moves = mutableMapOf<View, ContentMove>()
        val clips = mutableMapOf<View, Pair<Path, List<Any?>>>()
        val clippedShapes = ArrayList<Occluder>()
        // Where content shows after the moves: the guides keep clear of it, and it hides their glow.
        val shown = ArrayList<RectF>()
        val shownShapes = ArrayList<Occluder>()
        tapsSeen.clear()
        val obstacles = if (!corners) emptyList() else
            contentItems(host, shapedKeys).also { releaseUnseenTaps() }.mapNotNull { item ->
                val side = rails.entries.firstOrNull { clearance(item.rect, it.value) < band }
                // A background that reaches the bottom inside a corner, such as a selected tab's,
                // yields like a key: it is drawn only inside the corner's key region.
                if (side != null && item.fill && item.rect.bottom >= h - 1f) {
                    val region = regions.getValue(side.key)
                    val origin = bounds(item.view)
                    clips[item.view] = Path(region).apply { offset(-origin.left, -origin.top) } to
                        listOf(origin, side.key, key0)
                    clippedShapes += Occluder(item.rect, cornerRadius(item.view), region)
                    return@mapNotNull null
                }
                val cell = item.cell
                if (side != null && cell != null) fitInCell(item, cell, side.key, side.value, band)?.let { (move, moved) ->
                    moves[item.view] = move
                    shown += moved
                    shownShapes += Occluder(moved)
                    return@mapNotNull null
                }
                shown += item.rect
                shownShapes += Occluder(item.rect, if (item.fill) cornerRadius(item.view) else 0f)
                RectF(item.rect).apply { inset(-keyGap, -keyGap) }
            }
        yieldContent(moves)
        clipBackgrounds(clips)
        val key = listOf(key0, yielding.map { it.second }, obstacles, moves.values.toList(), shown, clips.values.map { it.second },
            shownShapes.map { it.radius })
        if (snapshot?.key == key) return

        val lines = guideLines(w, h, radii, calibration, obstacles).mapNotNull { (segment, line) -> line?.let { segment to it } }

        val clip = T2eCornerGeometry.path(w, h, radii.first.toFloat(), radii.second.toFloat(), calibration)
        val leftRegion = regions[true]
        val rightRegion = regions[false]
        val outerShapes = yielding.map { (view, rect) ->
            Occluder(rect, cornerRadius(view), if (rect.left < zones.first) leftRegion else rightRegion)
        } + clippedShapes
        snapshot = Snapshot(key, lowest.maxOfOrNull { it.second.bottom } ?: h, outerLeft?.second ?: RectF(), outerRight?.second ?: RectF(),
            leftRegion, rightRegion, clip, lines, lines.map { pathOf(it.second.points, close = false) }, emptyList(),
            if (corners) zones else null, if (corners) occluders(outerShapes + shownShapes, lines) else null)
        geometry.invalidateKeyShapes()
        refreshSurfaces(host)
        host.invalidate()
    }

    /**
     * The light guides of [buildCornerGuides] for a [w] by [h] chrome, stopping in front of
     * [obstacles]: one entry per segment, in [segments] order, with null where a segment has no room.
     */
    private fun guideLines(w: Float, h: Float, radii: Pair<Int, Int>, calibration: T2eCornerCalibration,
                           obstacles: List<RectF>): List<Pair<Segment, Polyline?>> {
        val groove = stroke * LightGuidePainter.GROOVE_SCALE
        val railInset = spacing.railInsetDp * density
        val gap = JOINT_DP * density + groove
        val (spans, units) = cornerSpans()
        val sides = segments.indices.groupBy { segments[it].left }
        val lines = arrayOfNulls<Polyline>(segments.size)
        val runs = cornerRuns(w, h, radii, calibration, obstacles, units, gap, paintedHalf())
        for ((left, indices) in sides) runs[left]?.partition(spans.getValue(left), units, gap, paintedHalf())
            ?.forEachIndexed { i, piece -> lines[indices[i]] = Polyline(piece) }
        return segments.mapIndexed { i, segment -> segment to lines[i] }
    }

    /**
     * The run each side's corner guides take, always on the corner itself: the free piece of the
     * corner that is long enough for every segment ([MIN_SEGMENT_DP] each, with joints and cap) and lies
     * closest to the corner's end, the same on both sides where one piece fits both. Content in the
     * corner yields before this (keys take the corner's shape, loose icons move), so a page's corner
     * is normally free. A side without such a piece shows no guides.
     */
    private fun cornerRuns(w: Float, h: Float, radii: Pair<Int, Int>, calibration: T2eCornerCalibration,
                           obstacles: List<RectF>, units: Int, gap: Float, cap: Float): Map<Boolean, Polyline> {
        val railInset = spacing.railInsetDp * density
        // Every visible segment at least MIN_SEGMENT_DP long: inner units lose a joint, the top unit
        // its cap and half a joint.
        val needed = units * (MIN_SEGMENT_DP * density + maxOf(gap, cap + gap / 2f))
        // On pages the glow stays inside the chrome, and a plain guide, whose cap [cap] keeps clear,
        // starts at its top; LED-only takes its height from the guides.
        val top = if (mode != Mode.CORNERS) Float.NEGATIVE_INFINITY else if (!ledGlow) 0f else LightGuidePainter.reach(stroke)
        class Side(val rail: Polyline, val free: List<Pair<Float, Float>>)
        val sides = listOf(true, false).associateWith { left ->
            val rail = displayEdge(left, radii, calibration, 0f, w, h).cornerInset(railInset)
            // Free pieces measured up from the corner's end, so both sides compare.
            Side(rail, freeIntervals(rail, obstacles, top).map { (a, b) -> rail.length - b to rail.length - a }.sortedBy { it.first })
        }
        fun pick(free: List<Pair<Float, Float>>) = free.filter { it.second - it.first >= needed - 0.01f }.minByOrNull { it.first }
        fun run(side: Side, piece: Pair<Float, Float>) =
            Polyline(side.rail.slice(side.rail.length - piece.second, side.rail.length - piece.first))
        val left = sides.getValue(true)
        val right = sides.getValue(false)
        pick(intersect(left.free, right.free))?.let { shared -> return mapOf(true to run(left, shared), false to run(right, shared)) }
        return sides.mapNotNull { (isLeft, side) -> pick(side.free)?.let { isLeft to run(side, it) } }.toMap()
    }

    private fun intersect(a: List<Pair<Float, Float>>, b: List<Pair<Float, Float>>): List<Pair<Float, Float>> =
        a.flatMap { x -> b.mapNotNull { y -> (maxOf(x.first, y.first) to minOf(x.second, y.second)).takeIf { it.first < it.second } } }

    /** The pieces of [rail], as arc length ranges, whose points keep clear of [obstacles] and lie at or below [top]. */
    private fun freeIntervals(rail: Polyline, obstacles: List<RectF>, top: Float): List<Pair<Float, Float>> {
        val step = density / 2f
        val result = ArrayList<Pair<Float, Float>>()
        var start: Float? = null
        var last = 0f
        var s = 0f
        while (true) {
            val p = rail.at(s)
            val free = p.y >= top && obstacles.none { it.contains(p.x, p.y) }
            if (free && start == null) start = s
            if (!free && start != null) { result += start to last; start = null }
            if (free) last = s
            if (s >= rail.length) break
            s = minOf(s + step, rail.length)
        }
        start?.let { result += it to last }
        return result
    }

    /**
     * Something visible under the chrome that shows content, as [rect] in chrome coordinates. A
     * loose icon or label, one outside any surface, carries the [cell] it may move in and the
     * [frame] its view takes on screen.
     */
    private class ContentItem(val view: View, val rect: RectF, val cell: RectF?, val frame: RectF = rect, val fill: Boolean = false)

    /**
     * Everything visible under [root] that shows content: surfaces and views with a background,
     * the text of text views, the drawable of image views, and other leaf views as a whole.
     * Container backgrounds wider than half the chrome are the panel, not content.
     */
    private fun contentItems(root: ViewGroup, skip: Set<View>): List<ContentItem> = buildList {
        // What a clipping ancestor, such as a scrolling tab row, hides is no content.
        var clip = RectF(0f, 0f, root.width.toFloat(), root.height.toFloat())
        fun keep(item: ContentItem) {
            val visible = RectF(item.rect)
            if (visible.intersect(clip)) add(ContentItem(item.view, visible, item.cell, item.frame, item.fill))
        }
        fun visit(view: View, filled: Boolean) {
            if (view.visibility != View.VISIBLE || view.width == 0 || view.height == 0 || view in skip) return
            val rect = bounds(view)
            val hasFill = view.background?.let { showsFor(it, view) } == true
            if (view is ViewGroup) {
                val surface = view !== root && hasFill && rect.width() < host.width / 2f
                if (surface) keep(ContentItem(view, rect, null, fill = true))
                val outer = clip
                if (view.clipChildren) clip = RectF(clip).apply { if (!intersect(rect)) setEmpty() }
                for (index in 0 until view.childCount) visit(view.getChildAt(index), filled || surface)
                clip = outer
                return
            }
            // A loose view may move in its parent when it is the parent's only visible child (a cell);
            // otherwise only inside its own bounds.
            val parent = view.parent as? ViewGroup
            val alone = parent != null && (0 until parent.childCount).count { parent.getChildAt(it).visibility == View.VISIBLE } == 1
            // A view with its own background keeps its content inside it.
            val cell = if (filled) null else (parent?.takeIf { alone && it !== root && !hasFill } ?: view).let(::bounds)
            // Where the view shows without the contour's own move: its transform, or the one it had before.
            val original = yielded[view]
            val transform = original?.transform ?: Transform.of(view)
            fun shown(local: RectF) = transform.map(view, local, rect)
            val frame = shown(RectF(0f, 0f, view.width.toFloat(), view.height.toFloat()))
            if (hasFill) keep(ContentItem(view, frame, null, fill = true))
            when {
                view is android.widget.TextView -> view.layout?.takeIf { view.text.isNotEmpty() }?.let { layout ->
                    val left = (0 until layout.lineCount).minOf { layout.getLineLeft(it) }
                    val right = (0 until layout.lineCount).maxOf { layout.getLineRight(it) }
                    keep(ContentItem(view, shown(RectF(view.totalPaddingLeft + left, view.totalPaddingTop + layout.getLineTop(0).toFloat(),
                        view.totalPaddingLeft + right, view.totalPaddingTop + layout.getLineBottom(layout.lineCount - 1).toFloat())), cell, frame))
                }
                view is android.widget.ImageView -> view.drawable?.let { drawable ->
                    val inner = RectF(0f, 0f, drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat())
                    (original?.imageMatrix ?: view.imageMatrix).mapRect(inner)
                    inner.offset(view.paddingLeft.toFloat(), view.paddingTop.toFloat())
                    keep(ContentItem(view, shown(inner), cell, frame))
                }
                !hasFill -> keep(ContentItem(view, frame, null))
            }
        }
        for (index in 0 until root.childCount) visit(root.getChildAt(index), false)
    }

    /**
     * Whether [background] paints anything. A gradient drawable with a transparent fill, such as an
     * unselected tab's, may still show an outline, so it is drawn once to find out.
     */
    private fun shows(background: android.graphics.drawable.Drawable): Boolean = showsFor(background, null)

    /** [shows] for the background of [owner], whose result is kept while the drawable does not change. */
    private fun showsFor(background: android.graphics.drawable.Drawable, owner: View?): Boolean = when (background) {
        is android.graphics.drawable.ColorDrawable -> Color.alpha(background.color) > 0
        is android.graphics.drawable.GradientDrawable -> {
            val fill = background.color?.let { it.getColorForState(background.state, it.defaultColor) }
            if (background.colors != null || fill != null && Color.alpha(fill) > 0) true else paintsCached(background, owner)
        }
        else -> true
    }

    /**
     * Whether a drawn [drawable] showed anything, kept while it does not change. The drawable's
     * invalidation callback, which [owner] (the view it is the background of) receives, passes a
     * [Tap] that forgets the result first: a drawable invalidates itself whenever its look changes,
     * as `setStroke` does, so the next layout draws it again. Without an owner nothing is kept.
     */
    private class Tap(owner: View) : android.graphics.drawable.Drawable.Callback {
        // The view owns its background, which is the weak key in the visibility cache.
        val ownerRef = java.lang.ref.WeakReference(owner)
        var visible: Boolean? = null
        var signature: List<Any?>? = null

        override fun invalidateDrawable(who: android.graphics.drawable.Drawable) {
            visible = null
            ownerRef.get()?.invalidateDrawable(who)
        }

        override fun scheduleDrawable(who: android.graphics.drawable.Drawable, what: Runnable, `when`: Long) {
            ownerRef.get()?.scheduleDrawable(who, what, `when`)
        }

        override fun unscheduleDrawable(who: android.graphics.drawable.Drawable, what: Runnable) {
            ownerRef.get()?.unscheduleDrawable(who, what)
        }
    }

    private val taps = java.util.WeakHashMap<android.graphics.drawable.Drawable, Tap>()
    /** Drawables asked about in the current pass over the page; the others are released after it. */
    private val tapsSeen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<android.graphics.drawable.Drawable, Boolean>())

    /** Drawables drawn to see whether they show anything, and their pixels; for tests. */
    internal var rasterized = 0
        private set
    internal var rasterizedPixels = 0L
        private set

    private fun paintsCached(drawable: android.graphics.drawable.Drawable, owner: View?): Boolean {
        if (owner != null) tapsSeen += drawable
        val signature = listOf(drawable.bounds.width(), drawable.bounds.height(), drawable.state.toList(), drawable.alpha, drawable.level)
        val tap = taps[drawable]?.takeIf { drawable.callback === it }
        tap?.visible?.takeIf { tap.signature == signature }?.let { return it }
        val visible = paints(drawable)
        if (owner != null && (tap != null || drawable.callback === owner)) {
            val kept = tap ?: Tap(owner).also { taps[drawable] = it; drawable.callback = it }
            kept.visible = visible
            kept.signature = signature
        }
        return visible
    }

    /** Gives every drawable a [Tap] listens to its view's callback back. */
    private fun releaseTaps() {
        for ((drawable, tap) in taps) if (drawable.callback === tap) drawable.callback = tap.ownerRef.get()
        taps.clear()
        tapsSeen.clear()
    }

    /**
     * After a pass over the page: gives the callback back for every drawable the pass did not
     * meet, such as the backgrounds of tabs the page has rebuilt, without waiting for them to be
     * collected.
     */
    private fun releaseUnseenTaps() {
        val unseen = taps.keys.filter { it !in tapsSeen }
        for (drawable in unseen) {
            val tap = taps.remove(drawable) ?: continue
            if (drawable.callback === tap) drawable.callback = tap.ownerRef.get()
        }
        tapsSeen.clear()
    }

    /**
     * Draws [drawable] at its bounds' size (or 48 dp square without bounds) and looks for any visible
     * pixel.
     */
    private fun paints(drawable: android.graphics.drawable.Drawable): Boolean {
        rasterized++
        val bounds = Rect(drawable.bounds)
        val width = bounds.width().takeIf { it > 0 } ?: (48f * density).roundToInt()
        val height = bounds.height().takeIf { it > 0 } ?: (48f * density).roundToInt()
        rasterizedPixels += width.toLong() * height
        val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
        if (bounds.isEmpty) {
            drawable.setBounds(0, 0, width, height)
            try { drawable.draw(Canvas(bitmap)) } finally { drawable.bounds = bounds }
        } else {
            // Drawn where it is, so its bounds, and with them its invalidation, stay untouched.
            drawable.draw(Canvas(bitmap).apply { translate(-bounds.left.toFloat(), -bounds.top.toFloat()) })
        }
        val pixels = IntArray(width * height).also { bitmap.getPixels(it, 0, width, 0, 0, width, height) }
        bitmap.recycle()
        return pixels.any { (it ushr 24) > 0 }
    }

    /** Shortest distance from [rect] to [rail]'s points; zero when one lies inside. */
    private fun clearance(rect: RectF, rail: Polyline): Float = rail.points.minOf { p ->
        kotlin.math.hypot(maxOf(rect.left - p.x, 0f, p.x - rect.right), maxOf(rect.top - p.y, 0f, p.y - rect.bottom))
    }

    /**
     * The smallest move of [item]'s content inward and up inside [cell] that keeps it [band] away
     * from [rail], with the content's rectangle after the move. The view moves with its content as
     * far as the cell allows, so its touch area follows at full size; an image may shrink as far as
     * keys let their icons shrink in the corners ([KeyboardBarGeometry.minimumContentScale]) and
     * shift its drawable inside the view, a label only moves.
     */
    private fun fitInCell(item: ContentItem, cell: RectF, left: Boolean, rail: Polyline, band: Float): Pair<ContentMove, RectF>? {
        val rect = item.rect
        val frame = item.frame
        val image = item.view is android.widget.ImageView
        val inward = if (left) 1f else -1f
        // The view's own shift range inside the cell.
        val viewDx = if (left) 0f..(cell.right - frame.right).coerceAtLeast(0f) else 0f..(frame.left - cell.left).coerceAtLeast(0f)
        val viewDy = 0f..(frame.top - cell.top).coerceAtLeast(0f)
        var scale = 1f
        while (scale >= (if (image) geometry.minimumContentScale else 1f) - 0.001f) {
            val halfW = rect.width() * scale / 2f
            val halfH = rect.height() * scale / 2f
            val maxDx = if (left) cell.right - rect.centerX() - halfW else rect.centerX() - halfW - cell.left
            val maxDy = rect.centerY() - halfH - cell.top
            var best: Pair<Float, Float>? = null
            var dy = 0f
            while (dy <= maxDy) {
                var dx = 0f
                while (dx <= maxDx) {
                    if (best == null || kotlin.math.hypot(dx, dy) < kotlin.math.hypot(best.first, best.second)) {
                        val cx = rect.centerX() + inward * dx
                        val cy = rect.centerY() - dy
                        val box = RectF(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
                        val vdx = dx.coerceIn(viewDx)
                        val vdy = dy.coerceIn(viewDy)
                        val moved = RectF(frame).apply { offset(inward * vdx, -vdy) }
                        // A label moves only with its view; an image stays inside its view.
                        val fits = if (image) moved.contains(box) else vdx == dx && vdy == dy
                        if (fits && clearance(box, rail) >= band) best = dx to dy
                    }
                    dx += density
                }
                dy += density
            }
            best?.let { (dx, dy) ->
                val vdx = dx.coerceIn(viewDx)
                val vdy = dy.coerceIn(viewDy)
                val cx = rect.centerX() + inward * dx
                val cy = rect.centerY() - dy
                return ContentMove(inward * vdx, -vdy, scale, inward * (dx - vdx), -(dy - vdy)) to
                    RectF(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
            }
            scale -= 0.05f
        }
        return null
    }

    private fun findCanvasRow(view: View): Pair<View, KeyboardBarRowGeometry.CanvasRow>? {
        if (view.visibility != View.VISIBLE) return null
        KeyboardBarRowGeometry.canvasRow(view)?.let { return view to it }
        if (view is ViewGroup) for (index in view.childCount - 1 downTo 0) findCanvasRow(view.getChildAt(index))?.let { return it }
        return null
    }

    private fun bounds(view: View) = RectF(Rect(0, 0, view.width, view.height).also { host.offsetDescendantRectToMyCoords(view, it) })

    /** Surfaces cache their prepared shape; a new contour model must reach every key drawable. */
    private fun refreshSurfaces(view: View) {
        view.background?.invalidateSelf()
        view.invalidate()
        if (view is ViewGroup) for (index in 0 until view.childCount) refreshSurfaces(view.getChildAt(index))
    }

    /** Bottom-row keys share the row's rounded rectangle; the outer ones follow the inset corner. */
    private fun keyShape(width: Float, height: Float, bounds: RectF, radius: Float, left: Boolean, right: Boolean,
                         strokeInset: Float): Path? {
        val snap = snapshot ?: return null
        if (bounds.bottom < snap.keyBottom - strokeInset - 1f) return null
        if (snap.cornerZones != null) {
            // Keys of the lowest row that reach into a corner yield to its guides there.
            val (leftEnd, rightStart) = snap.cornerZones
            val region = when { bounds.left < leftEnd -> snap.leftRegion; bounds.right > rightStart -> snap.rightRegion; else -> null } ?: return null
            return Path().apply {
                addRoundRect(bounds, radius, radius, Path.Direction.CW)
                op(region, Path.Op.INTERSECT)
                op(snap.displayClip, Path.Op.INTERSECT)
            }
        }
        val tolerance = strokeInset + 1f
        val path = Path().apply { addRoundRect(bounds, radius, radius, Path.Direction.CW) }
        when {
            kotlin.math.abs(bounds.left - snap.leftKey.left) <= tolerance -> snap.leftRegion?.let { path.op(it, Path.Op.INTERSECT) }
            kotlin.math.abs(bounds.right - snap.rightKey.right) <= tolerance -> snap.rightRegion?.let { path.op(it, Path.Op.INTERSECT) }
        }
        path.op(snap.displayClip, Path.Op.INTERSECT)
        return path
    }

    // ------------------------------------------------------------------ drawing

    /** Draws over the chrome's children, inside its display clip. */
    fun drawOver(canvas: Canvas) {
        val snap = snapshot ?: return
        if (mode == Mode.KEYS_ONLY) return
        if (mode == Mode.BAR) drawRowDetails(canvas, snap)
        val theme = theme ?: return
        if (!ledsVisible) return
        canvas.save()
        snap.occluders?.let(canvas::clipOutPath)
        snap.segmentPaths.forEachIndexed { index, path ->
            val color = guideColor(snap.segments[index].first, theme)
            if (theme.ledGlow) lightGuide.draw(canvas, path, stroke, color, theme)
            else canvas.drawPath(path, plainPaint.apply { strokeWidth = stroke; this.color = color })
        }
        canvas.restore()
    }

    /** The colour [segment]'s guide shows now; it belongs to the segment, not to its place among the guides that have room. */
    internal fun guideColor(segment: Segment, theme: KeyboardThemeColors = this.theme!!): Int =
        colors.getOrNull(segments.indexOfFirst { it === segment })?.takeUnless { it == UNSET } ?: theme.ledInactive

    /**
     * A key or other content that hides the guides' glow, in the shape it is drawn with: its
     * [rect] rounded by [radius] and, for a key that yields to a corner, cut to its [region].
     */
    private class Occluder(val rect: RectF, val radius: Float = 0f, val region: Path? = null)

    /** The radius [view]'s surface is drawn with; another kind of background counts as its rectangle. */
    private fun cornerRadius(view: View): Float = when (val background = view.background) {
        is CurvedCornerButtonDrawable -> background.cornerRadius
        is android.graphics.drawable.GradientDrawable -> background.cornerRadius
        else -> 0f
    }

    /**
     * What hides the guides' glow: the [shapes] of keys and content as they are drawn, so the glow
     * lights the panel right up to a rounded key corner. Each is grown by a pixel for its
     * antialiased edge and kept only when in reach.
     */
    private fun occluders(shapes: List<Occluder>, lines: List<Pair<Segment, Polyline>>): Path? {
        val reach = LightGuidePainter.reach(stroke) + density
        val zones = lines.map { (_, line) ->
            RectF(line.points.minOf { it.x }, line.points.minOf { it.y }, line.points.maxOf { it.x }, line.points.maxOf { it.y })
                .apply { inset(-reach, -reach) }
        }
        fun near(rect: RectF) = !rect.isEmpty && zones.any { RectF.intersects(it, rect) }
        val union = Path()
        for (item in shapes) if (near(item.rect)) {
            val shape = Path().apply {
                if (item.radius > 0f) addRoundRect(item.rect, item.radius, item.radius, Path.Direction.CW)
                else addRect(item.rect, Path.Direction.CW)
            }
            item.region?.let { shape.op(it, Path.Op.INTERSECT) }
            union.op(shape, Path.Op.UNION)
        }
        if (union.isEmpty) return null
        val edge = Path()
        Paint().apply { style = Paint.Style.STROKE; strokeWidth = 2f }.getFillPath(union, edge)
        union.op(edge, Path.Op.UNION)
        return union
    }

    private val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }

    /**
     * The design's quiet details: a faint top highlight on the panel, thin dividers between the
     * suggestions, and a hairline between suggestions and keys, kept clear of the light guides.
     */
    private fun drawRowDetails(canvas: Canvas, snap: Snapshot) {
        detailPaint.strokeWidth = 0.6f * density
        detailPaint.color = Color.argb(26, 255, 255, 255)
        // The highlight stops short of guides that climb to the panel's top, outside their glow.
        val reach = LightGuidePainter.reach(stroke) + density
        fun climbing(left: Boolean) = snap.segments.filter { it.first.left == left }.flatMap { it.second.points }.filter { it.y < reach }
        val from = climbing(true).maxOfOrNull { it.x + reach } ?: 0f
        val to = climbing(false).minOfOrNull { it.x - reach } ?: host.width.toFloat()
        if (to > from) canvas.drawLine(from, detailPaint.strokeWidth / 2f, to, detailPaint.strokeWidth / 2f, detailPaint)
        val tiles = snap.suggestionTiles
        if (tiles.size < 2) return
        detailPaint.color = Color.argb(30, 255, 255, 255)
        for ((a, b) in tiles.zipWithNext()) {
            val x = (a.right + b.left) / 2f
            val inset = a.height() * 0.3f
            canvas.drawLine(x, a.top + inset, x, a.bottom - inset, detailPaint)
        }
        val y = tiles.maxOf { it.bottom }
        val margin = 10f * density
        detailPaint.strokeWidth = 0.5f * density
        detailPaint.color = Color.argb(90, 0, 0, 0)
        canvas.drawLine(snap.leftKey.right + margin, y, snap.rightKey.left - margin, y, detailPaint)
        detailPaint.color = Color.argb(13, 255, 255, 255)
        canvas.drawLine(snap.leftKey.right + margin, y + detailPaint.strokeWidth, snap.rightKey.left - margin,
            y + detailPaint.strokeWidth, detailPaint)
    }

    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var shadowBlur: Pair<Float, BlurMaskFilter>? = null

    /**
     * Keys of the bottom row: soft drop shadow, a vertical gradient around the key colour and a
     * thin highlight along the top edge. Suggestion tiles above have no surface, only a pressed tint.
     */
    private fun paintKey(canvas: Canvas, path: Path, global: RectF, normal: Int, pressedColor: Int,
                         pressed: Boolean, alpha: Int): Boolean {
        val snap = snapshot ?: return false
        if (mode != Mode.BAR) return false
        if (snap.suggestionTiles.any { RectF.intersects(it, global) && global.bottom <= it.bottom + 1f }) {
            if (pressed) {
                keyPaint.shader = null; keyPaint.style = Paint.Style.FILL
                keyPaint.color = withAlpha(pressedColor, 0.28f * alpha / 255f)
                canvas.drawPath(path, keyPaint)
            }
            return true
        }
        if (global.bottom < snap.keyBottom - 3f * density) return false
        val bounds = RectF().also { path.computeBounds(it, true) }
        val blurRadius = 2.2f * density
        val blur = shadowBlur?.takeIf { it.first == blurRadius }?.second
            ?: BlurMaskFilter(blurRadius, BlurMaskFilter.Blur.NORMAL).also { shadowBlur = blurRadius to it }
        shadowPaint.maskFilter = blur
        shadowPaint.color = Color.argb((140 * alpha / 255f).toInt(), 0, 0, 0)
        canvas.save(); canvas.translate(0f, 1.1f * density); canvas.drawPath(path, shadowPaint); canvas.restore()
        val base = if (pressed) pressedColor else normal
        keyPaint.style = Paint.Style.FILL
        keyPaint.color = Color.WHITE
        keyPaint.alpha = alpha
        keyPaint.shader = LinearGradient(0f, bounds.top, 0f, bounds.bottom, shade(base, 0.10f), shade(base, -0.12f),
            Shader.TileMode.CLAMP)
        canvas.drawPath(path, keyPaint)
        keyPaint.shader = null
        val light = luminance(base) > 0.25f
        keyPaint.style = Paint.Style.STROKE
        keyPaint.strokeWidth = 0.6f * density
        keyPaint.color = Color.argb(((if (light) 0.16f else 0.09f) * alpha).toInt(), 255, 255, 255)
        canvas.save()
        canvas.clipRect(bounds.left, bounds.top, bounds.right, bounds.top + 3f * density)
        canvas.drawPath(path, keyPaint)
        canvas.restore()
        return true
    }

    private fun shade(color: Int, amount: Float): Int {
        val target = if (amount >= 0f) 255 else 0
        val t = kotlin.math.abs(amount)
        fun mix(c: Int) = (c + (target - c) * t).roundToInt().coerceIn(0, 255)
        return Color.argb(Color.alpha(color), mix(Color.red(color)), mix(Color.green(color)), mix(Color.blue(color)))
    }

    private fun luminance(color: Int): Float =
        (0.2126f * Color.red(color) + 0.7152f * Color.green(color) + 0.0722f * Color.blue(color)) / 255f

    private fun withAlpha(color: Int, alpha: Float): Int = Color.argb(
        (Color.alpha(color) * alpha).roundToInt().coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    // ------------------------------------------------------------------ LED states

    /** Projects the modifier state of [status] onto the segments. */
    fun updateLeds(status: StatusBarController.StatusSnapshot) {
        val theme = theme ?: return
        fun color(locked: Boolean, active: Boolean) = when {
            locked -> theme.ledLocked
            active -> theme.ledActive
            else -> theme.ledInactive
        }
        val shiftLocked = status.capsLockEnabled
        val byState = mapOf(
            ModifierLedState.SHIFT to color(shiftLocked, (status.shiftPhysicallyPressed || status.shiftOneShot) && !shiftLocked),
            ModifierLedState.CTRL to color(status.ctrlLatchActive,
                (status.ctrlPhysicallyPressed || status.ctrlOneShot) && !status.ctrlLatchActive),
            ModifierLedState.ALT to color(status.altLatchActive,
                (status.altPhysicallyPressed || status.altOneShot) && !status.altLatchActive),
            ModifierLedState.SYM to when (status.symPage) {
                1, 3, 4 -> theme.ledActive
                2 -> theme.ledLocked
                else -> if (status.symPhysicallyPressed) theme.ledActive else theme.ledInactive
            }
        )
        segments.forEachIndexed { index, segment -> animateTo(index, segment.state?.let(byState::getValue) ?: theme.ledInactive) }
    }

    private fun animateTo(index: Int, target: Int) {
        if (targets[index] == target) return
        targets[index] = target
        val from = colors[index].takeUnless { it == UNSET } ?: theme?.ledInactive ?: target
        animators[index]?.cancel()
        if (!host.isAttachedToWindow || from == target) { colors[index] = target; host.invalidate(); return }
        animators[index] = ValueAnimator.ofArgb(from, target).apply {
            duration = 200
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { colors[index] = it.animatedValue as Int; host.invalidate() }
            start()
        }
    }

    internal fun segmentColor(index: Int): Int = targets[index]

    // ------------------------------------------------------------------ touch

    private var longPress: Runnable? = null
    private var downX = 0f
    private var downY = 0f

    /**
     * Handles touches the contour owns: drops those outside the display contour and turns a long
     * press on a light guide into [onLedLongPress]. Returns null to let the chrome dispatch.
     */
    fun dispatchTouch(event: MotionEvent): Boolean? {
        val snap = snapshot?.takeUnless { mode == Mode.KEYS_ONLY } ?: return null
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (mode != Mode.LEDS_ONLY && !contains(snap.displayClip, event.x, event.y)) return false
                val reach = stroke * LightGuidePainter.GROOVE_SCALE / 2f + LED_TOUCH_SLOP_DP * density
                // A control under the finger keeps its touch, up to its edge; the long press on a
                // light guide takes free panel only.
                if (snap.segments.any { it.second.distanceTo(event.x, event.y) <= reach } && touchTarget(event.x, event.y) == null) {
                    downX = event.x; downY = event.y
                    longPress = Runnable { longPress = null; onLedLongPress?.invoke() }.also {
                        host.postDelayed(it, ViewConfiguration.getLongPressTimeout().toLong())
                    }
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> longPress?.let {
                if (kotlin.math.hypot(event.x - downX, event.y - downY) > ViewConfiguration.get(context).scaledTouchSlop) {
                    host.removeCallbacks(it); longPress = null
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> longPress?.let {
                host.removeCallbacks(it); longPress = null
                return true
            }
        }
        return null
    }

    /**
     * The deepest visible view under ([x], [y]) that takes a click or a long click, its own
     * transform included; null for free panel. Views wider than half the chrome are the panel.
     */
    private fun touchTarget(x: Float, y: Float): View? {
        val inverse = android.graphics.Matrix()
        fun find(group: ViewGroup, px: Float, py: Float): View? {
            for (index in group.childCount - 1 downTo 0) {
                val child = group.getChildAt(index)
                if (child.visibility != View.VISIBLE) continue
                val point = floatArrayOf(px + group.scrollX - child.left, py + group.scrollY - child.top)
                if (!child.matrix.isIdentity && child.matrix.invert(inverse)) inverse.mapPoints(point)
                if (point[0] < 0f || point[1] < 0f || point[0] >= child.width || point[1] >= child.height) continue
                (child as? ViewGroup)?.let { find(it, point[0], point[1]) }?.let { return it }
                if ((child.isClickable || child.isLongClickable) && child.width < host.width / 2f) return child
            }
            return null
        }
        return find(host, x, y)
    }

    private fun contains(path: Path, x: Float, y: Float): Boolean =
        Region().apply { setPath(path, Region(0, 0, host.width, host.height)) }.contains(x.toInt(), y.toInt())

    private fun pathOf(points: List<Pt>, close: Boolean) = Path().apply {
        points.forEachIndexed { index, p -> if (index == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) }
        if (close) close()
    }

    companion object {
        /** The established chrome: the modifier indicators as arcs in the display corners. */
        const val SHELL_ARC = "arc"
        const val SHELL_CONTOUR = "contour"

        const val JOINT_DP = 3.5f
        const val STROKE_DP = 1.4f
        /** A corner flatter than this, against the horizontal, counts as the straight bottom edge. */
        const val FLAT_DEGREES = 15.0
        private const val LED_TOUCH_SLOP_DP = 6f
        /** The shortest a light guide segment gets; a shorter free run of a corner holds no guides. */
        private const val MIN_SEGMENT_DP = 8f
        private const val CORNER_STEPS = 256
        private const val UNSET = 1

        /**
         * Titan 2 Elite, from its modifier map: Alt and Sym of the upper physical row above the
         * outer keys, Shift (tracked as one state) along both corners, Ctrl at the Fn key inside
         * the right Shift.
         */
        val TITAN_2_ELITE = listOf(
            Segment(ModifierLedState.ALT, left = true, arcSpan = null),
            Segment(ModifierLedState.SHIFT, left = true, arcSpan = 0 to 3),
            Segment(ModifierLedState.SYM, left = false, arcSpan = null),
            Segment(ModifierLedState.SHIFT, left = false, arcSpan = 0 to 2),
            Segment(ModifierLedState.CTRL, left = false, arcSpan = 2 to 1)
        )
    }
}
