package rocks.pkb.plektra.inputmethod.bar

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Pure geometry for keyboard bars whose outer keys and LED light guides follow the display
 * corner. Everything is derived from one base contour, the calibrated display edge of one side:
 *
 * - the outer key's contour is the base offset inward by `railInset + keyGap`, joined to the
 *   key top by a tangent fillet;
 * - the LED centreline is the key outline (top edge, fillet, inset contour) offset outward by
 *   `keyGap`, so it runs parallel to the key everywhere and, along the corner, concentric to the
 *   display edge; it ends where the bottom run begins, leaving the straight bottom edge free;
 * - LED segments are pieces of the centreline: one above the outer key, the corner divided into
 *   equal units.
 *
 * No Android types: the model is testable on the plain JVM and converted to paths by the caller.
 */
internal data class Pt(val x: Float, val y: Float)

/** An open polyline with arc-length parametrisation. */
internal class Polyline(val points: List<Pt>) {
    init { require(points.size >= 2) { "A polyline needs at least two points" } }

    private val lengths = FloatArray(points.size).also { acc ->
        for (i in 1 until points.size) acc[i] = acc[i - 1] + distance(points[i - 1], points[i])
    }

    val length: Float get() = lengths.last()

    /** Arc length at vertex [index]. */
    fun lengthAt(index: Int): Float = lengths[index]

    /** The point at arc length [s], clamped to the polyline. */
    fun at(s: Float): Pt {
        if (s <= 0f) return points.first()
        if (s >= length) return points.last()
        val i = segmentAt(s)
        val span = lengths[i + 1] - lengths[i]
        val t = if (span > 0f) (s - lengths[i]) / span else 0f
        return lerp(points[i], points[i + 1], t)
    }

    /** The piece between arc lengths [from] and [to], including both interpolated end points. */
    fun slice(from: Float, to: Float): List<Pt> {
        val a = from.coerceIn(0f, length)
        val b = to.coerceIn(a, length)
        return buildList {
            add(at(a))
            for (i in points.indices) if (lengths[i] > a && lengths[i] < b) add(points[i])
            add(at(b))
        }
    }

    /**
     * Arc length of the first crossing of the vertical line [x], or null when the polyline never
     * reaches it. Works for x increasing or decreasing along the polyline.
     */
    fun lengthAtX(x: Float): Float? {
        for (i in 0 until points.lastIndex) {
            val p = points[i]
            val q = points[i + 1]
            if ((x - p.x) * (x - q.x) > 0f) continue
            val t = if (q.x != p.x) (x - p.x) / (q.x - p.x) else 0f
            return lengths[i] + (lengths[i + 1] - lengths[i]) * t
        }
        return null
    }

    /**
     * The polyline moved by [distance] along each vertex normal, positive to the right of the
     * travel direction in screen coordinates (y down). The vertex count stays the same, so
     * vertex i of every offset of one polyline lies on the same normal.
     */
    fun offset(distance: Float): Polyline = Polyline(points.indices.map { i ->
        val before = points[(i - 1).coerceAtLeast(0)]
        val after = points[(i + 1).coerceAtMost(points.lastIndex)]
        val dx = after.x - before.x
        val dy = after.y - before.y
        val norm = hypot(dx, dy).coerceAtLeast(1e-6f)
        Pt(points[i].x - dy / norm * distance, points[i].y + dx / norm * distance)
    })

    /** Shortest distance from ([x], [y]) to the polyline. */
    fun distanceTo(x: Float, y: Float): Float {
        var best = Float.MAX_VALUE
        for (i in 0 until points.lastIndex) {
            val p = points[i]
            val q = points[i + 1]
            val vx = q.x - p.x
            val vy = q.y - p.y
            val len2 = vx * vx + vy * vy
            val t = if (len2 > 0f) (((x - p.x) * vx + (y - p.y) * vy) / len2).coerceIn(0f, 1f) else 0f
            best = minOf(best, hypot(x - (p.x + vx * t), y - (p.y + vy * t)))
        }
        return best
    }

    private fun segmentAt(s: Float): Int {
        var low = 0
        var high = points.lastIndex - 1
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (lengths[mid] <= s) low = mid else high = mid - 1
        }
        return low
    }

    companion object {
        fun distance(a: Pt, b: Pt): Float = hypot(b.x - a.x, b.y - a.y)
        fun lerp(a: Pt, b: Pt, t: Float): Pt = Pt(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
    }
}

/**
 * One side of a contour bar: the outer key's outline and the LED centreline around it.
 *
 * @param base the calibrated display edge of this side in screen pixels, running from above the
 *   bar down the side, around the corner and along the bottom to the middle of the screen.
 * @param cornerEndIndex the vertex of [base] where the corner ends and the bottom run begins.
 * @param railInset distance of the LED centreline from the display edge.
 * @param keyGap distance from the LED centreline to the key edge.
 * @param rowTop common top of all keys in the row.
 * @param innerX the outer key's inner edge.
 * @param filletRadius radius joining the key top to the inset contour, normally the key radius.
 */
internal class ContourSide(
    base: Polyline,
    private val rightSide: Boolean,
    private val cornerEndIndex: Int,
    railInset: Float,
    keyGap: Float,
    private val rowTop: Float,
    private val innerX: Float,
    filletRadius: Float
) {
    // offset() moves to the right of the travel direction: outward on the left side (top→bottom→
    // right), inward on the right side (top→bottom→left).
    private val inward = if (rightSide) 1f else -1f

    /** The outer key's contour without the fillet: the display edge inset by railInset + keyGap. */
    val keyEdge: Polyline = base.offset(inward * (railInset + keyGap))

    /** The common bottom of all keys in the row: where [keyEdge] runs along the bottom edge. */
    val keyBottom: Float = keyEdge.points.last().y

    val fillet: Float
    val filletCentre: Pt
    /** First vertex of [keyEdge] in the zone below the fillet, parallel to the display edge. */
    val zoneStartIndex: Int

    init {
        val topX = keyEdge.at(keyEdge.lengthAtY(rowTop) ?: 0f).x
        val room = kotlin.math.abs(innerX - topX)
        fillet = filletRadius.coerceAtMost(room / 2f).coerceAtMost((keyBottom - rowTop) / 2f).coerceAtLeast(0f)
        // Centres of circles tangent to keyEdge lie on the offset by the fillet radius; the one on
        // the line rowTop + fillet is also tangent to the key top.
        val centres = base.offset(inward * (railInset + keyGap + fillet))
        val index = centres.points.indexOfFirst { it.y >= rowTop + fillet }.coerceAtLeast(1)
        val a = centres.points[index - 1]
        val b = centres.points[index]
        val t = if (b.y != a.y) ((rowTop + fillet - a.y) / (b.y - a.y)).coerceIn(0f, 1f) else 0f
        filletCentre = Polyline.lerp(a, b, t)
        zoneStartIndex = index.coerceAtMost(cornerEndIndex)
    }

    /** The fillet from the key top (exclusive) to the tangent point on [keyEdge] (inclusive). */
    private fun filletPoints(): List<Pt> {
        val c = filletCentre
        val tangent = keyEdge.points[zoneStartIndex]
        val start = atan2(-1.0, 0.0)
        var sweep = atan2((tangent.y - c.y).toDouble(), (tangent.x - c.x).toDouble()) - start
        while (sweep > PI) sweep -= 2 * PI
        while (sweep <= -PI) sweep += 2 * PI
        return (1..FILLET_STEPS).map { step ->
            val angle = start + sweep * step / FILLET_STEPS
            Pt(c.x + fillet * cos(angle).toFloat(), c.y + fillet * sin(angle).toFloat())
        }
    }

    /**
     * The outer key's outline from its inner edge along its top edge outward, around the fillet,
     * down the inset contour through the corner and along the bottom run until it passes the
     * inner edge again. Vertex 1 ends the top edge, vertex 1 + FILLET_STEPS ends the fillet.
     */
    private val outline: Polyline = Polyline(buildList {
        add(Pt(innerX, rowTop))
        add(Pt(filletCentre.x, rowTop))
        addAll(filletPoints())
        val bottom = keyEdge.points.subList(zoneStartIndex + 1, keyEdge.points.size)
        val past = bottom.indexOfFirst { it.x * -inward >= innerX * -inward }
        addAll(if (past < 0) bottom else bottom.subList(0, maxOf(past + 1, cornerEndIndex - zoneStartIndex)))
    })

    /**
     * The LED centreline: [outline] moved outward by keyGap, parallel to the key everywhere: above
     * the outer key, around its fillet, along the corner and on along the bottom to the key's
     * inner edge. Where a guide ends on it is the caller's choice ([innerEnd], [flatEnd]).
     */
    val rail: Polyline = outline.offset(-inward * keyGap)

    /** Arc length of [rail] where the fillet ends and the corner part begins. */
    val cornerStart: Float get() = rail.lengthAt(1 + FILLET_STEPS)

    /**
     * Arc length of [rail] below the key where it reaches the key's inner edge, less [clearance]:
     * a round cap of that radius ends flush with the edge.
     */
    fun innerEnd(clearance: Float): Float {
        val target = innerX + inward * clearance
        for (i in (1 + FILLET_STEPS) until rail.points.lastIndex) {
            val p = rail.points[i]
            val q = rail.points[i + 1]
            if ((target - p.x) * (target - q.x) > 0f) continue
            val t = if (q.x != p.x) (target - p.x) / (q.x - p.x) else 0f
            return rail.lengthAt(i) + (rail.lengthAt(i + 1) - rail.lengthAt(i)) * t
        }
        return rail.length
    }

    /**
     * Arc length of [rail] where the corner flattens to less than [degrees] from the horizontal, or
     * where it reaches the key's inner edge if that comes first: below that the guide would run
     * along the straight bottom edge.
     */
    fun flatEnd(degrees: Double, clearance: Float): Float {
        val limit = kotlin.math.tan(Math.toRadians(degrees)).toFloat()
        for (i in (1 + FILLET_STEPS) until rail.points.lastIndex) {
            val p = rail.points[i]
            val q = rail.points[i + 1]
            val dx = kotlin.math.abs(q.x - p.x)
            if (dx > 0f && kotlin.math.abs(q.y - p.y) < dx * limit) return minOf(rail.lengthAt(i), innerEnd(clearance))
        }
        return innerEnd(clearance)
    }

    /** Arc length of the first point of [rail] at or below [y]. */
    fun railLengthAtY(y: Float): Float {
        for (i in 0 until rail.points.lastIndex) {
            val p = rail.points[i]
            val q = rail.points[i + 1]
            if (q.y < y) continue
            if (p.y >= y) return rail.lengthAt(i)
            val t = (y - p.y) / (q.y - p.y)
            return rail.lengthAt(i) + (rail.lengthAt(i + 1) - rail.lengthAt(i)) * t
        }
        return rail.length
    }

    /**
     * Outline of the region inside the outer key's contour: the key top from far inside to the
     * fillet, the fillet, the inset contour and the bottom run, closed far inside. Intersecting a
     * key's rounded rectangle with this region yields the outer key.
     */
    fun keyRegion(farInsideX: Float): List<Pt> = buildList {
        val c = filletCentre
        add(Pt(farInsideX, rowTop - 4096f))
        add(Pt(c.x, rowTop - 4096f))
        add(Pt(c.x, rowTop))
        addAll(filletPoints())
        addAll(keyEdge.points.subList(zoneStartIndex + 1, keyEdge.points.size))
        add(Pt(farInsideX, keyEdge.points.last().y))
    }

    /**
     * LED segments on [rail], from the outside inward: the first runs above the outer key from
     * its inner edge into the fillet; the part from the corner to [end] is divided into [arcUnits]
     * equal units and each further segment covers the units in [arcSpans] (first unit, count),
     * so a side with fewer segments stretches one of them and both sides keep the same mirrored
     * form. Joints between neighbours are [gap] wide between centrelines; [capClearance] keeps the
     * round cap of the first segment inside the key's inner edge.
     */
    fun cornerSegments(arcSpans: List<Pair<Int, Int>>, arcUnits: Int, gap: Float, capClearance: Float,
                       end: Float = innerEnd(capClearance)): List<List<Pt>> {
        val corner = cornerStart
        val unit = (end - corner) / arcUnits
        val top = rail.slice(capClearance, corner - gap / 2f)
        return listOf(top) + arcSpans.map { (first, count) ->
            val start = corner + first * unit + gap / 2f
            val to = corner + (first + count) * unit - if (first + count < arcUnits) gap / 2f else 0f
            rail.slice(start, maxOf(start, to))
        }
    }

    private fun Polyline.lengthAtY(y: Float): Float? {
        for (i in 0 until points.lastIndex) {
            val p = points[i]
            val q = points[i + 1]
            if ((y - p.y) * (y - q.y) > 0f) continue
            val t = if (q.y != p.y) (y - p.y) / (q.y - p.y) else 0f
            return lengthAt(i) + (lengthAt(i + 1) - lengthAt(i)) * t
        }
        return null
    }

    companion object {
        const val FILLET_STEPS = 24
    }
}

/**
 * Pieces of this polyline for segments that cover [spans] (first unit, count) of [units] equal
 * units, with joints [gap] wide between neighbours; the first piece starts [capClearance] after
 * the beginning and the last one ends at the end.
 */
internal fun Polyline.partition(spans: List<Pair<Int, Int>>, units: Int, gap: Float, capClearance: Float): List<List<Pt>> {
    val unit = length / units
    return spans.map { (first, count) ->
        val start = if (first == 0) capClearance else first * unit + gap / 2f
        val end = (first + count) * unit - if (first + count < units) gap / 2f else 0f
        slice(start, maxOf(start, end))
    }
}

/**
 * The calibrated display edge of one side as a polyline: from [above] down the side, around the
 * corner and along the bottom to the middle; [cornerEndIndex] marks where the corner ends.
 */
internal class DisplayEdge(val line: Polyline, val cornerEndIndex: Int, val rightSide: Boolean) {
    private val inward = if (rightSide) 1f else -1f

    /** The edge moved [distance] into the screen. */
    fun inset(distance: Float): Polyline = line.offset(inward * distance)

    /** The corner part of the edge moved [distance] into the screen, from its top to its end. */
    fun cornerInset(distance: Float): Polyline = Polyline(inset(distance).points.subList(1, cornerEndIndex + 1))
}
