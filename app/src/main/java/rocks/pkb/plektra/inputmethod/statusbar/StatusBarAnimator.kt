package rocks.pkb.plektra.inputmethod.statusbar

import android.animation.ValueAnimator
import android.view.View
import rocks.pkb.plektra.inputmethod.KeyboardMotionPolicy

/**
 * Handles animations for status bar elements.
 * 
 * Provides standardized fade-in/fade-out animations for variations row
 * and other status bar components.
 */
class StatusBarAnimator {
    
    companion object {
        private const val FADE_IN_DURATION_MS = 75L
        private const val FADE_OUT_DURATION_MS = 50L
    }
    
    private var currentAnimator: ValueAnimator? = null
    
    /**
     * Animates a view fading in (alpha 0 -> 1).
     * 
     * @param view The view to animate
     * @param onComplete Optional callback when animation completes
     */
    fun animateIn(view: View, onComplete: (() -> Unit)? = null) {
        currentAnimator?.cancel()
        currentAnimator = null
        currentAnimator = KeyboardMotionPolicy.fadeIn(view, FADE_IN_DURATION_MS) {
            currentAnimator = null
            onComplete?.invoke()
        }
    }
    
    /**
     * Animates a view fading out (alpha 1 -> 0).
     * 
     * @param view The view to animate
     * @param hideAfter If true, sets visibility to GONE after animation
     * @param onComplete Optional callback when animation completes
     */
    fun animateOut(view: View, hideAfter: Boolean = true, onComplete: (() -> Unit)? = null) {
        currentAnimator?.cancel()
        currentAnimator = null
        currentAnimator = KeyboardMotionPolicy.fadeOut(view, FADE_OUT_DURATION_MS, hideAfter) {
            currentAnimator = null
            onComplete?.invoke()
        }
    }
    
    /**
     * Immediately shows a view without animation.
     * 
     * @param view The view to show
     */
    fun showImmediate(view: View) {
        currentAnimator?.cancel()
        currentAnimator = null
        view.alpha = 1f
        view.visibility = View.VISIBLE
    }
    
    /**
     * Immediately hides a view without animation.
     * 
     * @param view The view to hide
     */
    fun hideImmediate(view: View) {
        currentAnimator?.cancel()
        currentAnimator = null
        view.visibility = View.GONE
        view.alpha = 1f
    }
    
    /**
     * Cancels any running animation.
     */
    fun cancel() {
        currentAnimator?.cancel()
        currentAnimator = null
    }
    
    /**
     * Checks if an animation is currently running.
     */
    fun isAnimating(): Boolean = currentAnimator?.isRunning == true
}
