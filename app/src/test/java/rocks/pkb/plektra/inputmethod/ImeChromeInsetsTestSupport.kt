package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.view.RoundedCorner
import android.view.WindowInsets
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Dispatches IME window insets to the keyboard chrome as on a gesture-navigation device: a 96 px
 * stable gesture zone, 64 px of it mandatory, and a caption bar (96 px by default) while visible.
 */
internal fun dispatchImeInsets(
    chrome: ImeChromeLayout,
    captionVisible: Boolean,
    radius: Int = 0,
    navigationBottom: Int = 0,
    captionHeight: Int = 96
): ImeChromeLayout {
    val platform = WindowInsets.Builder()
        .setInsetsIgnoringVisibility(WindowInsets.Type.navigationBars(), android.graphics.Insets.of(0, 0, 0, navigationBottom))
        .setInsetsIgnoringVisibility(WindowInsets.Type.systemGestures(), android.graphics.Insets.of(0, 0, 0, 96))
        .setInsets(WindowInsets.Type.mandatorySystemGestures(), android.graphics.Insets.of(0, 0, 0, 64))
        .setInsets(WindowInsets.Type.captionBar(), android.graphics.Insets.of(0, 0, 0, if (captionVisible) captionHeight else 0))
        .setVisible(WindowInsets.Type.captionBar(), captionVisible)
        // The builder writes into a shared empty corner set; set both corners every time.
        .setRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT, RoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT, radius, radius, 1200 - radius))
        .setRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT, RoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT, radius, 1080 - radius, 1200 - radius))
        .build()
    // The display reports the same corners as the window, as on a device.
    TestDisplayCorners.setBottomRadius(android.view.Display.DEFAULT_DISPLAY, radius)
    ViewCompat.dispatchApplyWindowInsets(chrome, WindowInsetsCompat.toWindowInsetsCompat(platform, chrome))
    return chrome
}

/** Parent that counts the insets requests of its children (`requestApplyInsets`). */
internal class InsetsRequestRecorder(context: Context) : FrameLayout(context) {
    var requests = 0

    @Deprecated("Counts the path requestApplyInsets takes to the window.")
    override fun requestFitSystemWindows() {
        requests++
        @Suppress("DEPRECATION")
        super.requestFitSystemWindows()
    }
}
