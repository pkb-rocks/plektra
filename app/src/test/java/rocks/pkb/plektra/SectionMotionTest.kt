package rocks.pkb.plektra

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SectionMotionTest {
    private val source = SectionPill(205f, 160f, 118f, 36f)
    private val target = SectionPill(180f, 43f, 170f, 36f)
    private val start = SectionPull(2, 2f)
    private fun SectionPull.show(position: Float) =
        frame(position, reveal = 1f, reduced = false)

    @Test
    fun onlyTheSourceStretchesUntilContact() {
        var lastY = source.y - source.height / 2
        for (i in 1..32) {
            val position = 2f - i / 100f
            val state = start.move(2, position).show(position)
            val shape = requireNotNull(state.bridge(source, target))
            assertFalse(state.linked)
            assertEquals(1f, state.emphasis(2), 0f)
            assertEquals(0f, state.colorWeight(1), 0f)
            assertTrue(shape.waistY in shape.endY..lastY)
            assertTrue(shape.tipRadius > 0f)
            lastY = shape.waistY
        }
        assertTrue(start.show(1.66f).linked)
    }

    @Test
    fun ownershipChangesAtTheHapticBoundaryWithoutMovingTheContour() {
        val before = start.show(1.5f)
        val after = start.move(1, 1.5f).show(1.5f)
        val a = requireNotNull(before.bridge(source, target))
        val b = requireNotNull(after.bridge(target, source))
        assertEquals(2, before.active)
        assertEquals(1, after.active)
        assertEquals(a.startY, b.endY, .001f)
        assertEquals(a.waistY, b.waistY, .001f)
        assertEquals(a.halfWidth, b.halfWidth, .001f)
        assertEquals(a.center, b.center, .001f)
        for (i in 1..2) assertEquals(before.emphasis(i), after.emphasis(i), .001f)
    }

    @Test
    fun aStationaryFingerHoldsEveryFrameAndReversalRetracesIt() {
        for (dir in listOf(-1, 1)) {
            var pull = start
            val frames = (0..99).map { i ->
                val position = 2f + dir * i / 100f
                val active = if (i < 50) 2 else 2 + dir
                pull = pull.move(active, position)
                val frame = pull.show(position)
                repeat(5) {
                    pull = pull.move(active, position)
                    assertEquals(frame, pull.show(position))
                }
                frame
            }
            for (i in 99 downTo 0) {
                val position = 2f + dir * i / 100f
                pull = pull.move(if (i < 50) 2 else 2 + dir, position)
                assertEquals(frames[i], pull.show(position))
            }
        }
    }

    @Test
    fun theTailDetachesOnTheWayToTheCenterThenGrowsTowardsTheNextStep() {
        var state = start.move(1, 1.5f)
        var lastWidth = Float.MAX_VALUE
        var lastLength = Float.MAX_VALUE
        for (i in 0..99) {
            val position = 1.5f - i / 200f
            state = state.move(1, position)
            val frame = state.show(position)
            val shape = requireNotNull(frame.bridge(target, source))
            assertEquals(i < 34, frame.linked)
            assertTrue(shape.halfWidth <= lastWidth)
            lastWidth = shape.halfWidth
            if (!frame.linked) {
                val length = shape.waistY - shape.startY
                assertTrue(length in 0f..lastLength)
                lastLength = length
            }
        }
        state = state.move(1, 1f)
        assertEquals(SectionMotion(1), state.show(1f))
        val onward = state.move(1, .84f).show(.84f)
        assertEquals(0, onward.other)
        assertFalse(onward.linked)
    }

    @Test
    fun theUserCanReverseBeforeAndAfterTheTransfer() {
        val near = start.move(2, 1.54f)
        assertTrue(near.show(1.54f).linked)
        assertFalse(near.move(2, 1.8f).show(1.8f).linked)
        assertEquals(SectionMotion(2), near.move(2, 2f).show(2f))
        val back = near.move(1, 1.4f).move(1, 1.2f).move(1, 1.4f)
        assertEquals(2, back.show(1.4f).other)
        assertEquals(2, back.move(2, 1.51f).show(1.51f).active)
    }

    @Test
    fun upAndDownMirrorAndLeaveTheTextClear() {
        for (i in 1..50) {
            val delta = i / 100f
            val up = requireNotNull(start.show(2f - delta).bridge(source, target))
            val lower = target.copy(y = 2f * source.y - target.y)
            val down = requireNotNull(start.show(2f + delta).bridge(source, lower))
            assertEquals(2f * source.y, up.waistY + down.waistY, .001f)
            assertTrue(up.waistY in up.endY..up.startY)
            assertTrue(down.waistY in down.startY..down.endY)
        }
    }

    @Test
    fun noPhantomBridgeOnEntrySkipOverlapOrReducedMotion() {
        assertNull(SectionPull(1, 1.44f).show(1.44f).other)
        assertNull(start.move(0, 0f).show(0f).other)
        assertNull(start.show(1.6f).bridge(source, target.copy(y = 145f)))
        assertNull(start.show(1.6f).bridge(source.copy(width = 30f), target))
        val next = start.move(1, 1.45f)
        assertEquals(SectionMotion(1), next.frame(1.45f, 1f, reduced = true))
    }
}
