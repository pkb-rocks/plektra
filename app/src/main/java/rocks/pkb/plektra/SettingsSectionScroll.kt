package rocks.pkb.plektra

import android.provider.Settings
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * A scrolling settings page that lets the thumb jump between its sections, in the
 * spirit of a launcher's alphabet strip.
 *
 * - At rest one quiet, compact dot row sits in a narrow gutter at the right, one dot per
 *   section heading ([SettingsSectionDivider]); the current section's dot is emphasized.
 *   Both edges respond; a pane can limit that ([LocalSectionJumpSides]).
 * - A vertical drag that starts on either track opens the section fan at once:
 *   the page dims and every section title of the page is written out on a soft
 *   curve next to the thumb. Moving up or down jumps straight to the section under
 *   the thumb; pulling inward bends the curve further, neighbours following softly.
 *   Each real section change gives one system haptic tick.
 * - A sideways movement or a tap is left alone, so Android's back gesture, rows and
 *   ordinary scrolling keep working. Release or cancel closes the fan.
 * - Pages with fewer than [MIN_SECTIONS] sections behave like a plain scrolling page.
 *   Dots and fan are decorative for TalkBack, which keeps its heading navigation.
 */
/** Which screen edges carry the section track. Two panes each use their outer edge, so none sits at the fold. */
internal enum class SectionJumpSides { Both, Start, End }

internal val LocalSectionJumpSides = androidx.compose.runtime.staticCompositionLocalOf { SectionJumpSides.Both }

/** Each mounted divider owns one entry, even when translated titles coincide. */
internal class SettingsSectionIndex {
    private val sections = mutableStateMapOf<Any, Pair<String, Float>>()
    var contentCoordinates: LayoutCoordinates? = null
    val ordered = derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) {
        sections.values.sortedBy { it.second }
    }

    fun onSection(id: Any, label: String, coordinates: LayoutCoordinates) {
        val root = contentCoordinates ?: return
        if (!coordinates.isAttached || !root.isAttached) return
        val y = root.localPositionOf(coordinates, Offset.Zero).y
        // Placement can run on every scroll frame. Only publish actual changes.
        val previous = sections[id]
        if (previous == null || previous.first != label || previous.second != y) {
            sections[id] = label to y
        }
    }

    fun remove(id: Any) {
        sections.remove(id)
    }
}

@Composable
internal fun SettingsSectionScrollColumn(
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    reserveTrackSpace: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val index = remember { SettingsSectionIndex() }
    val ordered by index.ordered
    val density = LocalDensity.current
    val topMargin = with(density) { 8.dp.toPx() }
    // Where the reading anchor stands between two headings, as a continuous section index.
    val progress by remember(scrollState, topMargin) {
        derivedStateOf {
            val y = readingAnchor(scrollState, topMargin)
            val next = ordered.indexOfFirst { it.second > y }
            when {
                ordered.isEmpty() -> 0f
                next == 0 -> 0f
                next < 0 -> ordered.lastIndex.toFloat()
                else -> {
                    val from = ordered[next - 1].second
                    (next - 1) + ((y - from) / (ordered[next].second - from)).coerceIn(0f, 1f)
                }
            }
        }
    }
    val reduceMotion = rememberReducedMotion()
    // While the fan is open, the section position under the thumb (fractional); null otherwise.
    var dragPosition by remember { mutableStateOf<Float?>(null) }
    var settleTarget by remember { mutableStateOf<Int?>(null) }
    // The drop follows the scroll or the thumb freely and settles on its dot once movement stops.
    val indicator = remember { Animatable(0f) }
    LaunchedEffect(reduceMotion, scrollState, topMargin) {
        snapshotFlow { Triple(progress, scrollState.isScrollInProgress, dragPosition ?: settleTarget?.toFloat()) }.collect { (value, scrolling, thumb) ->
            when {
                thumb != null -> indicator.snapTo(if (reduceMotion) kotlin.math.round(thumb) else thumb)
                reduceMotion -> indicator.snapTo(kotlin.math.floor(value))
                scrolling -> indicator.snapTo(value)
                else -> indicator.animateTo(
                    kotlin.math.floor(value),
                    spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMediumLow)
                )
            }
        }
    }
    fun sectionScroll(position: Float): Int {
        if (ordered.isEmpty()) return scrollState.value
        val from = kotlin.math.floor(position).toInt().coerceIn(0, ordered.lastIndex)
        val to = (from + 1).coerceAtMost(ordered.lastIndex)
        val y = ordered[from].second + (ordered[to].second - ordered[from].second) * (position - from)
        return (y - topMargin).roundToInt().coerceIn(0, scrollState.maxValue)
    }
    // A normal scroll can interrupt the spring. Always release the marker in that case.
    LaunchedEffect(settleTarget) {
        val section = settleTarget ?: return@LaunchedEffect
        try {
            val target = sectionScroll(section.toFloat())
            if (reduceMotion) scrollState.scrollTo(target)
            else scrollState.animateScrollTo(target, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow))
        } finally {
            if (settleTarget == section) settleTarget = null
        }
    }

    SectionJumpArea(
        modifier = modifier,
        ordered = ordered,
        indicator = { indicator.value },
        sides = LocalSectionJumpSides.current,
        reduceMotion = reduceMotion,
        // Dragging scrolls continuously between sections, like scrolling by hand.
        onDrag = { position ->
            settleTarget = null
            dragPosition = position
            // Synchronous and allocation-free: no coroutine per pointer move.
            scrollState.dispatchRawDelta((sectionScroll(position) - scrollState.value).toFloat())
        },
        // Releasing settles page and drop on the section of the active marker.
        onRelease = { section ->
            settleTarget = section
            dragPosition = null
        }
    ) {
        CompositionLocalProvider(LocalSettingsSectionIndex provides index) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    // A narrow gutter keeps the dot row clear of the rows' content.
                    .padding(end = if (reserveTrackSpace || ordered.size >= MIN_SECTIONS) DOT_GUTTER else 0.dp)
                    // onPlaced fires on relayout only, not on every scroll frame.
                    .onPlaced { index.contentCoordinates = it },
                content = content
            )
        }
    }
}

/** The content with the edge tracks and, while dragging, the section fan on top. */
@Composable
private fun SectionJumpArea(
    modifier: Modifier,
    ordered: List<Pair<String, Float>>,
    indicator: () -> Float,
    sides: SectionJumpSides,
    reduceMotion: Boolean,
    onDrag: (Float) -> Unit,
    onRelease: (Int) -> Unit,
    content: @Composable () -> Unit
) {
    val view = LocalView.current
    val density = LocalDensity.current
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val trackPx = with(density) { TRACK_WIDTH.toPx() }
    val enabled = ordered.size >= MIN_SECTIONS
    // Per-frame drag values are read only while laying out and drawing the fan,
    // so moving the thumb neither recomposes the fan nor the page.
    var drag by remember { mutableStateOf<FanDrag?>(null) }
    val open by remember { derivedStateOf { drag != null } }
    val reveal = remember { Animatable(0f) }
    // The fan opens and closes softly; reduced motion shows and hides it at once.
    LaunchedEffect(open) {
        val target = if (open) 1f else 0f
        if (reduceMotion) reveal.snapTo(target)
        else reveal.animateTo(target, spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow))
    }
    // The last drag, kept for the fading fan; a plain holder, so writing it never recomposes.
    val lastDragHolder = remember { arrayOfNulls<FanDrag>(1) }
    var fanSide by remember { mutableStateOf(FanSide.End) }
    val titles = remember(ordered) { ordered.map { it.first } }
    val fanVisible by remember { derivedStateOf { open || reveal.value > 0.001f } }

    Box(
        modifier = modifier.pointerInput(ordered.size, sides, density, touchSlop) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val side = when {
                    sides != SectionJumpSides.End && down.position.x <= trackPx -> FanSide.Start
                    sides != SectionJumpSides.Start && down.position.x >= size.width - trackPx -> FanSide.End
                    else -> return@awaitEachGesture
                }
                // A vertical move starts the fan; a sideways one belongs to Back or the page.
                var startY: Float
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.first()
                    if (!change.pressed) return@awaitEachGesture
                    val delta = change.position - down.position
                    if (abs(delta.y) > touchSlop && abs(delta.y) >= abs(delta.x)) {
                        change.consume()
                        startY = change.position.y.coerceIn(0f, size.height.toFloat())
                        break
                    }
                    if (abs(delta.x) > touchSlop) return@awaitEachGesture
                }
                val count = ordered.size
                fun sectionAt(y: Float): Int = railIndex(y, size.height.toFloat(), count, density)
                // The fractional section under the thumb, measured along the marker rows.
                fun positionAt(y: Float): Float {
                    val h = size.height.toFloat()
                    val first = railY(0, count, h, density)
                    val step = if (count > 1) railY(1, count, h, density) - first else 1f
                    return ((y - first) / step).coerceIn(0f, (count - 1).toFloat())
                }
                var position = sectionAt(startY)
                fanSide = side
                val initial = positionAt(startY)
                var pull = SectionPull(position, initial)
                drag = FanDrag(side, down.position.x, startY, 0f, pull, initial)
                lastDragHolder[0] = drag
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onDrag(initial)
                try {
                    while (true) {
                        val change = awaitPointerEvent(PointerEventPass.Initial).changes.first()
                        if (!change.pressed) break
                        change.consume()
                        val y = change.position.y.coerceIn(0f, size.height.toFloat())
                        val inward = when (side) {
                            FanSide.End -> down.position.x - change.position.x
                            FanSide.Start -> change.position.x - down.position.x
                        }.coerceAtLeast(0f)
                        val next = sectionAt(y)
                        if (next != position) {
                            position = next
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                        val fraction = positionAt(y)
                        onDrag(fraction)
                        pull = pull.move(position, fraction)
                        drag = drag?.copy(y = y, pull = inward, selection = pull, position = fraction)
                        lastDragHolder[0] = drag
                    }
                } finally {
                    onRelease(position)
                    drag = null
                }
            }
        }
    ) {
        content()
        // One calm dot row per column, in its own gutter on the right; the left edge still works.

        if (fanVisible && lastDragHolder[0] != null) {
            SectionFan(
                titles = titles,
                side = fanSide,
                drag = { drag ?: lastDragHolder[0]!! },
                reveal = { reveal.value },
                reduceMotion = reduceMotion,
                retreat = { if (drag == null) reveal.value else 1f },
                modifier = Modifier.fillMaxSize()
            )
        }
        // The dot row stays visible above the fan, so the drop shows where the thumb is.
        if (enabled) DotTrack(ordered.size, indicator, FanSide.End, Modifier.fillMaxSize())
    }
}

/** Rail position of section [i]: evenly spread over the usable height. */
private fun railY(i: Int, count: Int, height: Float, density: androidx.compose.ui.unit.Density): Float {
    val margin = with(density) { RAIL_MARGIN.toPx() }
    // Like a launcher's alphabet, the sections span the whole edge, so the thumb finds each one.
    val usable = (height - 2 * margin).coerceAtLeast(1f)
    val step = usable / count
    return margin + step * (i + 0.5f)
}

private fun railIndex(y: Float, height: Float, count: Int, density: androidx.compose.ui.unit.Density): Int =
    (0 until count).minByOrNull { abs(railY(it, count, height, density) - y) } ?: 0

/**
 * The quiet resting dots: a compact, evenly spaced group centred on the edge, inside the page
 * margin so it never touches text. The accent drop marks the current section. Between two
 * sections it sticks to its dot, then stretches like an hourglass, two drops joined by a
 * pinched neck, and hops over; [indicator] is read while drawing, so scrolling only redraws.
 */
@Composable
private fun DotTrack(count: Int, indicator: () -> Float, side: FanSide, modifier: Modifier) {
    val dot = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
    val active = MaterialTheme.colorScheme.primary
    Canvas(modifier.clearAndSetSemantics { }) {
        val x = if (side == FanSide.Start) DOT_INSET.toPx() else size.width - DOT_INSET.toPx()
        val spacing = DOT_SPACING.toPx()
        val top = size.height / 2 - spacing * (count - 1) / 2
        val small = 2.dp.toPx()
        val big = 3.dp.toPx()
        for (i in 0 until count) drawCircle(dot, small, Offset(x, top + spacing * i))

        val value = indicator().coerceIn(0f, (count - 1).toFloat())
        val from = kotlin.math.floor(value).toInt().coerceAtMost(count - 1)
        val t = value - from
        // The head leaves first, the tail follows late: sticky at both ends, a quick hop between.
        // It hops just before the next heading reaches the reading anchor, where the section changes.
        val head = from + smoothStep(0.55f, 0.92f, t)
        val tail = from + smoothStep(0.75f, 1f, t)
        val headY = top + spacing * head
        val tailY = top + spacing * tail
        val stretch = ((head - tail)).coerceIn(0f, 1f)
        val headR = big - (big - small) * stretch * 0.4f
        val tailR = big - (big - small) * stretch * 0.7f
        if (headY - tailY > 0.5f) {
            // Hourglass neck: concave sides pinch towards the middle as the drop stretches.
            val midY = (headY + tailY) / 2
            val neck = minOf(headR, tailR) * (1f - 0.75f * stretch)
            val path = androidx.compose.ui.graphics.Path().apply {
                moveTo(x - tailR, tailY)
                quadraticTo(x - neck, midY, x - headR, headY)
                lineTo(x + headR, headY)
                quadraticTo(x + neck, midY, x + tailR, tailY)
                close()
            }
            drawPath(path, active)
        }
        drawCircle(active, tailR, Offset(x, tailY))
        drawCircle(active, headR, Offset(x, headY))
    }
}

/**
 * The line the reader is at: the top of the page at the very top, growing to the upper third of
 * the view as soon as one scrolls. So the top shows the first section and the end the one being read.
 */
private fun readingAnchor(scroll: ScrollState, topMargin: Float): Float {
    val third = maxOf(topMargin * 2, scroll.viewportSize / 3f)
    return scroll.value + minOf(third, topMargin * 2 + scroll.value)
}

private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3 - 2 * t)
}

/**
 * The section fan: a dimmed page and all section markers on a curve that bulges toward the
 * thumb. Only the selected label stretches. At the haptic crossing the new label
 * takes ownership and pulls in the tail, even when the finger has stopped.
 */
@Composable
private fun SectionFan(
    titles: List<String>,
    side: FanSide,
    drag: () -> FanDrag,
    reveal: () -> Float,
    reduceMotion: Boolean,
    retreat: () -> Float,
    modifier: Modifier
) {
    val density = LocalDensity.current
    val scrim = MaterialTheme.colorScheme.scrim
    val pillColor = MaterialTheme.colorScheme.primaryContainer
    val onPill = MaterialTheme.colorScheme.onPrimaryContainer
    val text = MaterialTheme.colorScheme.onSurface
    // Quiet markers stay readable over any row below them.
    val labelColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f)
    val count = titles.size
    val geometry = remember { FanGeometry() }
    val motion by remember(reduceMotion) {
        derivedStateOf {
            val current = drag()
            current.selection.frame(current.position, retreat(), reduceMotion)
        }
    }
    val nearest by remember { derivedStateOf { drag().selection.active } }
    Box(modifier.clearAndSetSemantics { }) {
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = reveal() }.background(scrim.copy(alpha = 0.62f)))
        Layout(
            contents = titles.mapIndexed { i, title ->
                @Composable {
                    Text(
                        text = title,
                        style = SettingsTypography.rowTitle(),
                        fontWeight = FontWeight.Medium,
                        color = if (i == nearest) onPill else text,
                        textAlign = if (side == FanSide.End) TextAlign.End else TextAlign.Start,
                        maxLines = 2,
                        modifier = Modifier
                            .drawBehind {
                                drawRoundRect(
                                    lerp(labelColor, pillColor, motion.colorWeight(i)),
                                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2)
                                )
                            }
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                    )
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .drawBehind { drawConnection(geometry, motion, pillColor, labelColor, reveal()) }
        ) { measurables, constraints ->
            val drag = drag()
            val reveal = reveal()
            val width = constraints.maxWidth.toFloat()
            val height = constraints.maxHeight.toFloat()
            val maxLabel = (width * 0.6f).roundToInt()
            val placeables = measurables.map { it.single().measure(Constraints(maxWidth = maxLabel)) }
            val sigma = (height / count).coerceAtMost(with(density) { RAIL_MAX_STEP.toPx() }) * 2.2f
            // The bulge grows when the thumb pulls inward; neighbours follow along the curve.
            val amplitude = (with(density) { FAN_BASE_BULGE.toPx() } + drag.pull * 0.9f)
                .coerceAtMost(width * 0.45f) * reveal
            val edge = with(density) { FAN_EDGE.toPx() }
            geometry.resize(count)
            geometry.weights = FloatArray(count)
            layout(constraints.maxWidth, constraints.maxHeight) {
                placeables.forEachIndexed { i, p ->
                    val railY = railY(i, count, height, density)
                    val weight = exp(-((railY - drag.y) / sigma).let { it * it })
                    geometry.weights[i] = weight
                    val inset = edge + amplitude * weight
                    val x = if (drag.side == FanSide.End) width - inset - p.width else inset
                    val y = (railY - p.height / 2f).coerceIn(0f, (height - p.height).coerceAtLeast(0f))
                    // The marker's own box; the pill scales it like the marker while drawing.
                    geometry.set(i, x.roundToInt().toFloat(), y.roundToInt().toFloat(), p.width.toFloat(), p.height.toFloat())
                    geometry.endAnchored = drag.side == FanSide.End
                    p.placeWithLayer(x.roundToInt(), y.roundToInt()) {
                        val c = motion.emphasis(i)
                        alpha = (0.55f + 0.45f * maxOf(weight, c)) * reveal
                        val scale = markerScale(weight, c)
                        scaleX = scale
                        scaleY = scale
                        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(
                            if (drag.side == FanSide.End) 1f else 0f, 0.5f
                        )
                    }
                }
            }
        }
    }
}

/** Pill rectangles of each marker, filled during layout and read while drawing. */
private class FanGeometry {
    var rects = FloatArray(0)
    var weights = FloatArray(0)
    var endAnchored = true
    fun resize(count: Int) { if (rects.size != count * 4) rects = FloatArray(count * 4) }
    fun set(i: Int, left: Float, top: Float, width: Float, height: Float) {
        rects[i * 4] = left; rects[i * 4 + 1] = top; rects[i * 4 + 2] = width; rects[i * 4 + 3] = height
    }
    val count get() = rects.size / 4
}

/** A marker's scale: quiet markers shrink with distance, the active one grows. */
private fun markerScale(weight: Float, closeness: Float): Float =
    (0.9f + 0.1f * weight) * (1f - closeness) + ACTIVE_SCALE * closeness

/** Connect only the opposing edges. The labels keep their full padding at every scale. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawConnection(
    geometry: FanGeometry,
    motion: SectionMotion,
    activeColor: Color,
    idleColor: Color,
    reveal: Float
) {
    val other = motion.other ?: return
    if (other !in 0 until geometry.count || motion.active !in 0 until geometry.count) return
    fun box(i: Int): SectionPill {
        val offset = i * 4
        val rect = geometry.rects
        val rawWidth = rect[offset + 2]
        val rawHeight = rect[offset + 3]
        val scale = markerScale(geometry.weights[i], motion.emphasis(i))
        val width = rawWidth * scale
        val x = if (geometry.endAnchored) rect[offset] + rawWidth - width / 2 else rect[offset] + width / 2
        return SectionPill(x, rect[offset + 1] + rawHeight / 2, width, rawHeight * scale)
    }
    val a = box(motion.active)
    val b = box(other)
    val bridge = motion.bridge(a, b) ?: return
    val y = bridge.startY
    val z = bridge.endY
    val mid = bridge.waistY
    val left = a.x - a.shoulder
    val right = a.x + a.shoulder
    val x = bridge.center
    val overlap = if (z > y) 1f else -1f
    val path = Path()
    path.moveTo(left, y)
    if (motion.linked) {
        val l = x - bridge.halfWidth
        val r = x + bridge.halfWidth
        val farLeft = b.x - b.shoulder
        val farRight = b.x + b.shoulder
        val near = y + (mid - y) * .32f
        val far = z + (mid - z) * .32f
        fun control(edge: Float, waist: Float) = edge + (waist - edge) * .74f
        path.cubicTo(control(left, l), y, l, near, l, mid)
        path.cubicTo(l, far, control(farLeft, l), z, farLeft, z)
        path.lineTo(farLeft, z + overlap)
        path.lineTo(farRight, z + overlap)
        path.lineTo(farRight, z)
        path.cubicTo(control(farRight, r), z, r, far, r, mid)
        path.cubicTo(r, near, control(right, r), y, right, y)
    } else {
        path.cubicTo(left + (x - left) * .7f, y, x - bridge.tipRadius, mid, x, mid)
        path.cubicTo(x + bridge.tipRadius, mid, right + (x - right) * .7f, y, right, y)
    }
    path.lineTo(right, y - overlap)
    path.lineTo(left, y - overlap)
    path.close()
    if (motion.linked) {
        val receiving = lerp(idleColor, activeColor, motion.tint)
        val fill = Brush.linearGradient(
            listOf(activeColor, activeColor, receiving),
            start = Offset(0f, y), end = Offset(0f, z)
        )
        drawPath(path, fill, alpha = reveal.coerceIn(0f, 1f))
    } else {
        drawPath(path, activeColor, alpha = reveal.coerceIn(0f, 1f))
    }
}

/** Animations are off when the system animator scale is 0. */
@Composable
internal fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
}

private enum class FanSide { Start, End }

private data class FanDrag(
    val side: FanSide,
    val startX: Float,
    val y: Float,
    val pull: Float,
    val selection: SectionPull,
    /** The fractional section under the thumb. */
    val position: Float
)

private const val MIN_SECTIONS = 3
/** The touch track at each edge; Android's back gesture is horizontal and stays free. */
private val TRACK_WIDTH = 28.dp
private val DOT_INSET = 6.dp
private val DOT_GUTTER = 10.dp
private val DOT_SPACING = 14.dp
private val RAIL_MARGIN = 32.dp
private val RAIL_MAX_STEP = 56.dp
private val FAN_EDGE = 28.dp
private val FAN_BASE_BULGE = 36.dp
/** How much the active marker grows. */
private const val ACTIVE_SCALE = 1.4f
