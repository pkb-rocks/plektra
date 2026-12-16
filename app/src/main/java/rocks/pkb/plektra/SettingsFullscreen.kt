package rocks.pkb.plektra

import android.content.Intent
import android.graphics.Rect
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST
import android.view.ViewTreeObserver
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.Placeable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Full-screen settings (app appearance › Full-screen settings).
 *
 * A settings window hides the status bar; the navigation bar, system gestures and the
 * IME stay untouched, and a swipe from the top edge shows the status bar transiently.
 * The page header then is the topmost row. Display cutouts are not padded away as a
 * blank strip: only header elements that actually meet a cutout move sideways.
 */

/**
 * Hides or shows the status bar of a settings [window]. Applied again on resume, as
 * other windows (or the system) may have shown it meanwhile.
 */
@Composable
internal fun SettingsSystemBars(window: Window, view: View, fullscreen: Boolean) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val originalCutout = remember(window) { window.attributes.layoutInDisplayCutoutMode }
    DisposableEffect(window, view, fullscreen, lifecycleOwner) {
        fun apply() {
            WindowCompat.getInsetsController(window, view).run {
                if (fullscreen) {
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    hide(WindowInsetsCompat.Type.statusBars())
                } else {
                    show(WindowInsetsCompat.Type.statusBars())
                }
            }
            // The manifest requests resize before the window attaches. A later Compose
            // effect can leave the first layout in pan mode, moving search below the camera.
            val cutout = when {
                !fullscreen -> originalCutout
                android.os.Build.VERSION.SDK_INT >= 30 -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            val params = window.attributes
            if (params.layoutInDisplayCutoutMode != cutout) {
                params.layoutInDisplayCutoutMode = cutout
                window.attributes = params
            }
        }
        apply()
        // Once more after the window is attached and shown; the first call can come too early.
        val reapply = Runnable { apply() }
        view.post(reapply)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) { apply(); view.post(reapply) }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            view.removeCallbacks(reapply)
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
}

/**
 * In a full-screen settings window the page ends above the IME, as a resizing window did
 * before edge to edge: fields on pages without their own IME handling stay visible.
 */
@Composable
internal fun SettingsImeArea(fullscreen: Boolean, content: @Composable () -> Unit) {
    if (!fullscreen) return content()
    Box(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.ime.exclude(WindowInsets.navigationBars).only(WindowInsetsSides.Bottom))
    ) { content() }
}

/** Display cutout rectangles in window pixels; tests and previews provide synthetic ones. */
internal val LocalDisplayCutoutRects = staticCompositionLocalOf<List<Rect>?> { null }

/**
 * Opens a search result. [SettingsScreen] provides its own handler, which highlights a
 * row on the current page in place; elsewhere the result opens through its setting link.
 */
internal val LocalSettingEntryNavigator = staticCompositionLocalOf<((SettingEntry) -> Unit)?> { null }

/** The cutouts the header must avoid: the real ones while the status bar is hidden, else none. */
@Composable
internal fun settingsHeaderCutouts(fullscreen: Boolean): List<Rect> {
    if (!fullscreen) return emptyList()
    LocalDisplayCutoutRects.current?.let { return it }
    val view = LocalView.current
    fun read() = ViewCompat.getRootWindowInsets(view)?.displayCutout?.boundingRects.orEmpty()
    var rects by remember(view) { mutableStateOf(read()) }
    // The rectangles move with rotation, folding and window changes even when the cutout
    // insets keep their values, so they are read again on every layout of the window.
    DisposableEffect(view) {
        val observer = view.viewTreeObserver
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            read().let { if (it != rects) rects = it }
        }
        observer.addOnGlobalLayoutListener(listener)
        rects = read()
        onDispose {
            val current = if (observer.isAlive) observer else view.viewTreeObserver
            if (current.isAlive) current.removeOnGlobalLayoutListener(listener)
        }
    }
    return rects
}

/** Horizontal placement of a header row's start, middle and end element. */
internal data class SettingsHeaderArrangement(
    val startX: Int,
    val middleX: Int,
    val middleWidth: Int,
    val endX: Int
)

internal object SettingsHeaderCutoutLayout {
    /**
     * Places the elements of a header row of [width]×[height] px, left to right. Without
     * a cutout this matches a Row with a weighted middle. A [cutouts] span (row-local x
     * range of a cutout that overlaps the row vertically, already widened by the gap)
     * pushes the start element right, the end element left, and gives the middle the
     * first free stretch that fits its [middlePreferred] width, else the first that
     * fits [middleMin], else the widest one.
     */
    fun arrange(
        width: Int,
        startWidth: Int,
        endWidth: Int,
        middlePreferred: Int,
        middleMin: Int,
        padStart: Int,
        padEnd: Int,
        cutouts: List<IntRange>
    ): SettingsHeaderArrangement {
        val spans = cutouts.filter { it.last > 0 && it.first < width }.sortedBy { it.first }
        fun overlaps(x: Int, w: Int): IntRange? = if (w <= 0) null else spans.firstOrNull { x < it.last && x + w > it.first }
        var startX = padStart
        while (true) startX = (overlaps(startX, startWidth) ?: break).last
        var endX = width - padEnd - endWidth
        while (true) endX = (overlaps(endX, endWidth) ?: break).first - endWidth
        val regionStart = startX + startWidth
        val regionEnd = max(regionStart, endX)
        val free = mutableListOf<IntRange>()
        var cursor = regionStart
        spans.forEach { span ->
            val blockedStart = max(span.first, regionStart)
            val blockedEnd = min(span.last, regionEnd)
            if (blockedEnd <= blockedStart) return@forEach
            if (blockedStart > cursor) free += cursor until blockedStart
            cursor = max(cursor, blockedEnd)
        }
        if (cursor < regionEnd) free += cursor until regionEnd
        val chosen = free.firstOrNull { it.count() >= middlePreferred }
            ?: free.firstOrNull { it.count() >= middleMin }
            ?: free.maxByOrNull { it.count() }
            ?: (regionStart until regionStart)
        return SettingsHeaderArrangement(startX, chosen.first, chosen.count(), endX)
    }
}

/**
 * The normal-state content of a header row while it shows something else, such as the
 * search field: measured, never placed, so the row keeps the height it has normally.
 */
internal class SettingsHeaderRowReference(
    val padStart: Dp,
    val start: @Composable () -> Unit,
    val middle: @Composable () -> Unit,
    val end: @Composable () -> Unit
)

/**
 * A header row: [start] (Back), [middle] (title or search field) and [end] (actions),
 * vertically centred in at least [minHeight] and at least as tall as [reference] would
 * be. Elements that meet one of [cutouts] (window pixels) are indented sideways; other
 * elements keep their place.
 */
/**
 * Where the last [SettingsHeaderRow] of a window was placed. A newly composed row starts
 * from it instead of from zero, so it does not lay out twice and jump on its first frame.
 */
internal class SettingsHeaderPlacement {
    var origin: Offset = Offset.Zero
    var height: Int = 0
}

internal val LocalSettingsHeaderPlacement = staticCompositionLocalOf<SettingsHeaderPlacement?> { null }

/**
 * How far the page around a header is shifted right now by a page transition, in pixels.
 * The header's back button undoes it: it sits at the same place on every page, so it holds
 * still while the pages slide.
 */
internal val LocalSettingsPageShift = staticCompositionLocalOf<() -> Float> { { 0f } }

@Composable
internal fun SettingsHeaderRow(
    cutouts: List<Rect>,
    padStart: Dp,
    padEnd: Dp,
    modifier: Modifier = Modifier,
    minHeight: Dp = 56.dp,
    padVertical: Dp = 4.dp,
    reference: SettingsHeaderRowReference? = null,
    start: @Composable () -> Unit,
    middle: @Composable () -> Unit,
    end: @Composable () -> Unit
) {
    val lastPlacement = LocalSettingsHeaderPlacement.current
    val pageShift = LocalSettingsPageShift.current
    var origin by remember { mutableStateOf(lastPlacement?.origin ?: Offset.Zero) }
    // The window size, read once placed: on the first layout the root view may not have one yet.
    var placedHeight by remember { mutableStateOf(lastPlacement?.height ?: 0) }
    val track = if (cutouts.isEmpty()) Modifier else Modifier.onPlaced {
        // Where the row rests: a page transition only shifts it for a moment.
        origin = it.positionInWindow() - Offset(pageShift(), 0f)
        placedHeight = it.size.height
        lastPlacement?.apply { this.origin = origin; height = placedHeight }
    }
    val gap = with(LocalDensity.current) { 4.dp.roundToPx() }
    val none: @Composable () -> Unit = {}
    // The reference is only measured; it must not reach accessibility or tests either.
    fun hidden(content: (@Composable () -> Unit)?): @Composable () -> Unit =
        if (content == null) none else ({ Box(Modifier.clearAndSetSemantics {}) { content() } })
    val steadyStart: @Composable () -> Unit = {
        Box(Modifier.graphicsLayer { translationX = -pageShift() }) { start() }
    }
    Layout(
        contents = listOf(steadyStart, middle, end, hidden(reference?.start), hidden(reference?.middle), hidden(reference?.end)),
        modifier = modifier.then(track)
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val vertical = padVertical.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val rtl = layoutDirection == LayoutDirection.Rtl

        class Measured(val start: List<Placeable>, val middle: List<Placeable>, val end: List<Placeable>,
                       val arrangement: SettingsHeaderArrangement, val height: Int)

        fun measureRow(startM: List<Measurable>, middleM: List<Measurable>, endM: List<Measurable>, pad: Dp): Measured {
            val startPlaceables = startM.map { it.measure(loose) }
            val endPlaceables = endM.map { it.measure(loose) }
            val startWidth = startPlaceables.maxOfOrNull { it.width } ?: 0
            val endWidth = endPlaceables.maxOfOrNull { it.width } ?: 0
            val sideHeight = max(startPlaceables.maxOfOrNull { it.height } ?: 0, endPlaceables.maxOfOrNull { it.height } ?: 0)
            val rowHeight = max(minHeight.roundToPx(), sideHeight + 2 * vertical)
            val spans = cutouts.mapNotNull { rect ->
                val top = rect.top - origin.y
                val bottom = rect.bottom - origin.y
                if (bottom <= 0 || top >= max(rowHeight, placedHeight)) return@mapNotNull null
                val left = (rect.left - origin.x).toInt()
                val right = (rect.right - origin.x).toInt()
                // Arranged left to right as in LTR; RTL mirrors the cutout instead.
                if (rtl) (width - right - gap)..(width - left + gap) else (left - gap)..(right + gap)
            }
            val arrangement = SettingsHeaderCutoutLayout.arrange(
                width = width,
                startWidth = startWidth,
                endWidth = endWidth,
                middlePreferred = middleM.maxOfOrNull { it.maxIntrinsicWidth(rowHeight) } ?: 0,
                middleMin = 120.dp.roundToPx(),
                padStart = pad.roundToPx(),
                padEnd = padEnd.roundToPx(),
                cutouts = spans
            )
            val middlePlaceables = middleM.map {
                it.measure(Constraints(minWidth = arrangement.middleWidth, maxWidth = arrangement.middleWidth))
            }
            val height = max(rowHeight, (middlePlaceables.maxOfOrNull { it.height } ?: 0) + 2 * vertical)
            return Measured(startPlaceables, middlePlaceables, endPlaceables, arrangement, height)
        }

        val row = measureRow(measurables[0], measurables[1], measurables[2], padStart)
        val referenceHeight = reference?.let { measureRow(measurables[3], measurables[4], measurables[5], it.padStart).height } ?: 0
        val height = max(row.height, referenceHeight)
        val arrangement = row.arrangement
        layout(width, height) {
            // placeRelative mirrors in RTL, matching the mirrored cutout spans.
            row.start.forEach { it.placeRelative(arrangement.startX, (height - it.height) / 2) }
            row.middle.forEach { it.placeRelative(arrangement.middleX, (height - it.height) / 2) }
            row.end.forEach { it.placeRelative(arrangement.endX, (height - it.height) / 2) }
        }
    }
}

/**
 * The page header, with [panel] (search results) hanging below it over the page down to
 * the window bottom. The header keeps its size, so the page underneath is neither
 * resized nor scrolled; drawn and hit-tested above its siblings while [panel] shows.
 */
@Composable
internal fun SettingsHeaderWithPanel(
    modifier: Modifier,
    searching: Boolean,
    onClose: () -> Unit,
    panel: (@Composable () -> Unit)?,
    header: @Composable (showSearchField: Boolean) -> Unit
) {
    val host = LocalView.current
    BoxWithConstraints(modifier.fillMaxWidth()) {
        // The popup draws in a separate window. Keep the page header painted
        // underneath so a frame between window updates cannot expose a blank row.
        Box(if (searching) Modifier.clearAndSetSemantics {} else Modifier) { header(false) }
        if (!searching) return@BoxWithConstraints

        // Search owns both keyboard and accessibility focus until its window closes.
        DisposableEffect(host) {
            val previous = host.importantForAccessibility
            host.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            onDispose { host.importantForAccessibility = previous }
        }
        val width = maxWidth
        Popup(onDismissRequest = onClose, properties = PopupProperties(focusable = true)) {
            SearchWindowSoftInputAdjust(host)
            Column(Modifier.width(width).fillMaxHeight()) {
                header(true)
                panel?.invoke()
            }
        }
    }
}

/**
 * The search window takes the soft input adjustment of the settings window below it. The popup
 * window has its own layout parameters without one, so the system could pan it, which in full
 * screen moves the header out of the lens axis ([SettingsSystemBars] resizes instead).
 */
@Composable
private fun SearchWindowSoftInputAdjust(host: View) {
    val content = LocalView.current
    DisposableEffect(content, host) {
        val window = content.rootView
        val params = window.layoutParams as? WindowManager.LayoutParams
        val hostParams = host.context.settingsActivity().window.attributes
        if (params != null && window !== host.rootView) {
            val adjust = hostParams.softInputMode and SOFT_INPUT_MASK_ADJUST
            val cutout = hostParams.layoutInDisplayCutoutMode
            if (window.isAttachedToWindow && (params.softInputMode and SOFT_INPUT_MASK_ADJUST != adjust ||
                    params.layoutInDisplayCutoutMode != cutout)) {
                params.layoutInDisplayCutoutMode = cutout
                params.softInputMode = withSoftInputAdjust(params.softInputMode, adjust)
                content.context.getSystemService(WindowManager::class.java).updateViewLayout(window, params)
            }
        }
        onDispose {}
    }
}

/** [mode] with its adjustment replaced by [adjust]; its state bits stay as they are. */
// Lint's flag check cannot follow masked window flags into a combined value.
@android.annotation.SuppressLint("WrongConstant")
private fun withSoftInputAdjust(mode: Int, adjust: Int): Int = (mode and SOFT_INPUT_MASK_ADJUST.inv()) or adjust

/** Global settings search results, shared by the main page and the page headers. */
@Composable
internal fun SettingsSearchResultList(
    query: String,
    results: List<SettingEntry>,
    onOpen: (SettingEntry) -> Unit,
    modifier: Modifier = Modifier
) {
    // A new query starts at the best match. Refreshing availability on resume keeps the position.
    val listState = key(query) { rememberLazyListState() }
    LazyColumn(modifier = modifier.fillMaxWidth(), state = listState) {
        if (results.isEmpty()) {
            item { SettingsSupportingText(stringResource(R.string.settings_search_no_results)) }
        } else {
            items(results, key = { it.id }) { entry ->
                SettingSearchResultRow(entry = entry, onClick = { onOpen(entry) })
            }
        }
        item { SettingsBottomSpacer() }
    }
}
