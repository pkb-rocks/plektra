package rocks.pkb.plektra.inputmethod

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.PopupWindow
import android.widget.ProgressBar
import androidx.recyclerview.widget.RecyclerView
import rocks.pkb.plektra.SettingsManager

/**
 * Central policy for keyboard UI animations, transitions, ripples, and decorative redraws.
 * When E-Ink mode is active, motion and decorative invalidations snap immediately to their
 * final functional state without intermediate frames.
 */
internal object KeyboardMotionPolicy {
    fun animationsEnabled(context: Context): Boolean = !SettingsManager.isEInkModeActive(context)

    fun decorativeRedrawsEnabled(context: Context): Boolean = !SettingsManager.isEInkModeActive(context)

    fun configurePopupWindow(popup: PopupWindow, context: Context) {
        popup.animationStyle = if (animationsEnabled(context)) -1 else 0
    }

    fun configureScrollableView(
        view: View,
        context: Context,
        normalOverScrollMode: Int = View.OVER_SCROLL_ALWAYS,
        normalScrollbarFadingEnabled: Boolean = true
    ) {
        if (decorativeRedrawsEnabled(context)) {
            view.overScrollMode = normalOverScrollMode
            view.isScrollbarFadingEnabled = normalScrollbarFadingEnabled
        } else {
            view.overScrollMode = View.OVER_SCROLL_NEVER
            view.isScrollbarFadingEnabled = false
        }
    }

    fun configureRecyclerView(
        recyclerView: RecyclerView,
        context: Context,
        normalOverScrollMode: Int = View.OVER_SCROLL_ALWAYS,
        defaultItemAnimator: RecyclerView.ItemAnimator? = null,
        normalScrollbarFadingEnabled: Boolean = true
    ) {
        configureScrollableView(
            view = recyclerView,
            context = context,
            normalOverScrollMode = normalOverScrollMode,
            normalScrollbarFadingEnabled = normalScrollbarFadingEnabled
        )
        recyclerView.itemAnimator = if (animationsEnabled(context)) defaultItemAnimator else null
    }

    fun configureLoadingIndicator(progressBar: ProgressBar, context: Context, visibleWhenEnabled: Boolean? = null) {
        if (!decorativeRedrawsEnabled(context)) {
            progressBar.visibility = View.GONE
            progressBar.indeterminateDrawable?.setVisible(false, false)
        } else {
            if (visibleWhenEnabled != null) {
                progressBar.visibility = if (visibleWhenEnabled) View.VISIBLE else View.GONE
            }
        }
    }

    fun animateAlpha(
        view: View,
        targetAlpha: Float,
        durationMs: Long,
        startDelayMs: Long = 0L,
        visibleBefore: Boolean = false,
        hideAfter: Boolean = false,
        onEnd: (() -> Unit)? = null
    ) {
        view.animate().cancel()
        if (visibleBefore) {
            view.visibility = View.VISIBLE
        }
        val effectiveDelayMs = startDelayMs.coerceAtLeast(0L)
        val effectiveDurationMs = if (animationsEnabled(view.context)) durationMs.coerceAtLeast(0L) else 0L
        if (effectiveDurationMs == 0L && effectiveDelayMs == 0L) {
            view.alpha = targetAlpha
            if (hideAfter) {
                view.visibility = View.GONE
            }
            onEnd?.invoke()
            return
        }
        view.animate()
            .setStartDelay(effectiveDelayMs)
            .alpha(targetAlpha)
            .setDuration(effectiveDurationMs)
            .setListener(
                if (hideAfter || onEnd != null) {
                    object : AnimatorListenerAdapter() {
                        private var cancelled = false

                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (cancelled) return
                            if (hideAfter) {
                                view.visibility = View.GONE
                            }
                            onEnd?.invoke()
                        }
                    }
                } else {
                    null
                }
            )
            .start()
    }

    fun fadeIn(view: View, durationMs: Long, onEnd: (() -> Unit)? = null): ValueAnimator? {
        if (!animationsEnabled(view.context) || durationMs <= 0L) {
            view.alpha = 1f
            view.visibility = View.VISIBLE
            onEnd?.invoke()
            return null
        }
        view.alpha = 0f
        view.visibility = View.VISIBLE
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { animation ->
                view.alpha = animation.animatedValue as Float
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    view.alpha = 1f
                    onEnd?.invoke()
                }
            })
            start()
        }
    }

    fun fadeOut(
        view: View,
        durationMs: Long,
        hideAfter: Boolean = true,
        onEnd: (() -> Unit)? = null
    ): ValueAnimator? {
        if (!animationsEnabled(view.context) || durationMs <= 0L) {
            if (hideAfter) {
                view.visibility = View.GONE
            }
            view.alpha = 1f
            onEnd?.invoke()
            return null
        }
        return ValueAnimator.ofFloat(1f, 0f).apply {
            duration = durationMs
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { animation ->
                view.alpha = animation.animatedValue as Float
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (hideAfter) {
                        view.visibility = View.GONE
                    }
                    view.alpha = 1f
                    onEnd?.invoke()
                }
            })
            start()
        }
    }
}
