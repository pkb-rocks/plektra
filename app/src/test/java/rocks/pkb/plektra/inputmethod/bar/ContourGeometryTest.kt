package rocks.pkb.plektra.inputmethod.bar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class ContourGeometryTest {
    private val width = 1080f
    private val height = 1200f
    private val radius = 100f

    /** Left display edge with a circular corner: down the side, around, along the bottom. */
    private fun leftBase(): Polyline = Polyline(buildList {
        add(Pt(0f, 900f))
        for (i in 0..256) {
            val a = PI / 2 * i / 256
            add(Pt((radius - radius * cos(a)).toFloat(), (height - radius + radius * sin(a)).toFloat()))
        }
        add(Pt(width / 2f, height))
    })

    private fun rightBase(): Polyline = Polyline(leftBase().points.map { Pt(width - it.x, it.y) })

    private fun side(right: Boolean = false) = ContourSide(if (right) rightBase() else leftBase(), right,
        cornerEndIndex = 257, railInset = 12f, keyGap = 12f, rowTop = 1086f, innerX = if (right) width - 129f else 129f, filletRadius = 21f)

    @Test
    fun keyEdgeAndRailAreConcentricWithTheDisplayCorner() {
        val side = side()
        for (p in side.keyEdge.points.drop(side.zoneStartIndex).filter { it.x < radius && it.y < height - 25f })
            assertEquals(radius - 24f, hypot(p.x - radius, p.y - (height - radius)), 0.05f)
        val corner = side.rail.points.drop(1 + ContourSide.FILLET_STEPS).filter { it.x <= radius }
        assertTrue(corner.size > 20)
        for (p in corner) assertEquals(radius - 12f, hypot(p.x - radius, p.y - (height - radius)), 0.05f)
        assertEquals(height - 24f, side.keyBottom, 0.01f)
    }

    @Test
    fun railWrapsTheOuterKeyAtTheKeyGap() {
        val side = side()
        val rail = side.rail.points
        // Above the key: horizontal at the key gap.
        assertEquals(1086f - 12f, rail[0].y, 0.01f)
        assertEquals(1086f - 12f, rail[1].y, 0.01f)
        // Around the fillet: concentric with it.
        val c = side.filletCentre
        for (p in rail.subList(2, 1 + ContourSide.FILLET_STEPS))
            assertEquals(side.fillet + 12f, hypot(p.x - c.x, p.y - c.y), 0.1f)
        // Along the corner and the bottom: the key gap from the key edge.
        for (p in rail.drop(1 + ContourSide.FILLET_STEPS)) assertEquals(12f, side.keyEdge.distanceTo(p.x, p.y), 0.1f)
        // It starts above the key's inner edge and runs along the bottom past it.
        assertEquals(129f, rail[0].x, 0.01f)
        assertTrue(rail.last().x >= 129f)
        assertEquals(height - 12f, rail.last().y, 0.5f)
        // Ending at the inner edge leaves a round cap flush with it.
        assertEquals(129f - 4f, side.rail.at(side.innerEnd(4f)).x, 0.05f)
    }

    @Test
    fun filletTouchesTheKeyTopAndTheInsetContour() {
        val side = side()
        val c = side.filletCentre
        assertEquals(21f, side.fillet, 0.001f)
        assertEquals(1086f + 21f, c.y, 0.01f)
        assertEquals(21f, side.keyEdge.distanceTo(c.x, c.y), 0.3f)
        assertTrue(side.keyRegion(width * 2f).none { it.y > side.keyBottom + 0.01f })
    }

    @Test
    fun segmentsHaveEqualJointsAndBothSidesTheSameForm() {
        val left = side().cornerSegments(listOf(0 to 1, 1 to 1, 2 to 1), 3, gap = 14f, capClearance = 4f)
        val right = side(right = true).cornerSegments(listOf(0 to 2, 2 to 1), 3, gap = 14f, capClearance = 4f)
        assertEquals(4, left.size)
        assertEquals(3, right.size)
        fun mirror(p: Pt) = Pt(width - p.x, p.y)
        fun close(a: Pt, b: Pt) = assertEquals(0f, hypot(a.x - b.x, a.y - b.y), 0.5f)
        // Top segment, first corner joint and end are mirror images; the two-unit segment spans two single ones.
        close(left[0].first(), mirror(right[0].first()))
        close(left[0].last(), mirror(right[0].last()))
        close(left[1].first(), mirror(right[1].first()))
        close(left[2].last(), mirror(right[1].last()))
        close(left[3].first(), mirror(right[2].first()))
        close(left[3].last(), mirror(right[2].last()))
        // Equal joints between neighbours on the left side.
        val rail = side().rail
        fun at(p: Pt) = (0..20000).map { rail.length * it / 20000f }.minBy { s -> rail.at(s).let { hypot(it.x - p.x, it.y - p.y) } }
        for ((a, b) in left.zipWithNext()) assertEquals(14f, at(b.first()) - at(a.last()), 0.3f)
        // The guide frames the key: it starts and ends a cap's clearance inside the key's inner edge.
        assertEquals(129f - 4f, left[0].first().x, 0.05f)
        assertEquals(129f - 4f, left[3].last().x, 0.05f)
        assertTrue((left + right).flatten().none { it.x > 129f - 3.9f && it.x < width - 129f + 3.9f })
    }

    @Test
    fun aCornerArcEndsWhereTheCornerFlattens() {
        val side = side()
        val end = side.flatEnd(15.0, 4f)
        val arc = Polyline(side.rail.slice(side.railLengthAtY(1086f + 4f), end))
        // From the key's top height down the corner ...
        assertEquals(1086f + 4f, arc.points.first().y, 0.05f)
        // ... to where it is still at least 15° steep, well before the straight bottom edge.
        val (a, b) = arc.points.takeLast(2)
        assertTrue(kotlin.math.atan2(b.y - a.y, b.x - a.x) >= Math.toRadians(14.0))
        assertTrue(arc.points.none { it.x > radius * 0.8f })
        // A corner that never flattens before the key's inner edge ends there.
        assertEquals(side.innerEnd(4f), side.flatEnd(0.0, 4f), 0.01f)
    }

    @Test
    fun polylineSliceAndProjectionRoundTrip() {
        val line = Polyline(listOf(Pt(0f, 0f), Pt(10f, 0f), Pt(10f, 10f)))
        assertEquals(20f, line.length, 0.0001f)
        assertEquals(Pt(10f, 5f), line.at(15f))
        assertEquals(4f, line.lengthAtX(4f)!!, 0.0001f)
        val piece = line.slice(5f, 15f)
        assertEquals(listOf(Pt(5f, 0f), Pt(10f, 0f), Pt(10f, 5f)), piece)
    }
}
