package rocks.pkb.plektra

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The haptic selection changes at half a step. Keep the original anchor while
 * crossing so a reversal retraces the same contour, even on a partial first step.
 */
internal data class SectionPull(
    val active: Int,
    val origin: Float,
    val previous: Int? = null
) {
    fun move(next: Int, position: Float): SectionPull {
        if (next != active) {
            if (abs(next - active) != 1) return SectionPull(next, position)
            if (next == previous) return SectionPull(next, origin)
            val anchor = if (previous == null) origin else active.toFloat()
            return SectionPull(next, anchor, active).move(next, position)
        }
        if (previous != null) {
            if ((position - active) * (previous - active) > 0f) return this
            return SectionPull(active, active.toFloat())
        }
        val closest = origin.coerceIn(minOf(position, active.toFloat()), maxOf(position, active.toFloat()))
        return if (closest != origin) copy(origin = closest) else this
    }

    fun frame(position: Float, reveal: Float, reduced: Boolean): SectionMotion {
        if (reduced) return SectionMotion(active)
        if (previous != null) {
            // Progress through the second half follows distance only. Release may fade the tail.
            val remainingDistance = ((position - active) * (previous - active) * 2f).coerceIn(0f, 1f)
            val retraction = 1f - remainingDistance * reveal.coerceIn(0f, 1f)
            if (retraction >= 1f) return SectionMotion(active)
            val pinch = ease(retraction / .34f)
            // Treat a fully pinched neck as detached even at a rounded sub-pixel boundary.
            val linked = pinch < 1f
            val retract = ease((retraction - .34f) / .66f)
            val remaining = 1f - ease(retraction / .65f)
            return SectionMotion(
                active, previous, .59f + .41f * pinch, .59f * remaining, remaining,
                linked = linked,
                extent = if (linked) .45f + .55f * pinch else 1f - retract,
                thickness = 1f - pinch
            )
        }
        val delta = position - origin
        if (abs(delta) <= .001f) return SectionMotion(active)
        val dir = if (delta > 0) 1 else -1
        val distance = abs(active + dir * .5f - origin).coerceAtLeast(.001f)
        val t = (abs(delta) / distance).coerceIn(0f, 1f) * reveal.coerceIn(0f, 1f)
        // The receiving surface stays flat until the tongue reaches it.
        val join = ease((t - .66f) / .34f)
        return SectionMotion(
            active, active + dir, 1f - .41f * join, .59f * ease(t), join,
            linked = t >= .66f,
            extent = if (t < .66f) ease(t / .66f) else 1f - .45f * join,
            thickness = sqrt(join)
        )
    }
}

private fun ease(value: Float): Float {
    val t = value.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

internal data class SectionMotion(
    val active: Int,
    val other: Int? = null,
    val primaryScale: Float = 1f,
    val secondaryScale: Float = 0f,
    val tint: Float = 0f,
    val linked: Boolean = false,
    val extent: Float = 0f,
    val thickness: Float = 0f
) {
    fun emphasis(i: Int) = when (i) {
        active -> primaryScale
        other -> secondaryScale
        else -> 0f
    }

    fun colorWeight(i: Int) = when (i) {
        active -> 1f
        other -> tint
        else -> 0f
    }
}

internal data class SectionPill(val x: Float, val y: Float, val width: Float, val height: Float) {
    val shoulder get() = ((width - height) / 2f).coerceAtLeast(0f)
}

/** The flat shoulders are the only places where the fluid can meet a label. */
internal data class SectionBridge(
    val startY: Float, val endY: Float,
    val center: Float, val waistY: Float,
    val halfWidth: Float, val tipRadius: Float
)

internal fun SectionMotion.bridge(a: SectionPill, b: SectionPill): SectionBridge? {
    if (other == null || extent <= 0f || a.shoulder < 1f || b.shoulder < 1f) return null
    val direction = if (b.y > a.y) 1 else -1
    val start = a.y + direction * a.height / 2f
    val end = b.y - direction * b.height / 2f
    val gap = end - start
    if (gap * direction < 1f) return null
    val mid = (a.x + b.x) / 2f
    fun anchor(box: SectionPill) = mid.coerceIn(box.x - box.shoulder * .6f, box.x + box.shoulder * .6f)
    val joint = (anchor(a) + anchor(b)) / 2f
    val center = if (linked) joint else a.x + (joint - a.x) * extent
    val width = minOf(minOf(a.height, b.height) * .26f, minOf(a.shoulder, b.shoulder) * .43f, abs(gap) * .17f)
    return SectionBridge(
        start, end, center, start + gap * extent, width * thickness,
        minOf(a.shoulder * .44f, abs(gap) * (.28f - .18f * extent))
    )
}
