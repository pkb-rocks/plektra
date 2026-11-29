package rocks.pkb.plektra.inputmethod.statusbar.button

import android.graphics.Color
import androidx.core.graphics.ColorUtils

internal data class ClipboardBadgePalette(
    val backgroundColor: Int,
    val textColor: Int,
    val borderColor: Int
)

/**
 * Resolves a high-contrast pill palette for the clipboard entry count badge so the number stays
 * legible against both the button surface and the underlying clipboard icon across every theme.
 */
internal object ClipboardBadgeColors {
    /** WCAG AA minimum contrast for normal/small text. */
    const val MIN_TEXT_CONTRAST = 4.5

    /** WCAG minimum contrast for graphical UI components. */
    const val MIN_BADGE_CONTRAST = 3.0

    fun resolve(surface: Int, iconColor: Int): ClipboardBadgePalette {
        val opaqueSurface = ColorUtils.compositeColors(surface, Color.BLACK)
        val opaqueIcon = ColorUtils.compositeColors(iconColor, opaqueSurface)
        val backgroundColor = listOf(opaqueIcon, Color.WHITE, Color.BLACK).firstOrNull { candidate ->
            ColorUtils.calculateContrast(candidate, opaqueSurface) >= MIN_BADGE_CONTRAST
        } ?: listOf(Color.WHITE, Color.BLACK).maxBy { ColorUtils.calculateContrast(it, opaqueSurface) }

        val textColor = listOf(Color.BLACK, Color.WHITE)
            .maxBy { ColorUtils.calculateContrast(it, backgroundColor) }

        return ClipboardBadgePalette(
            backgroundColor = backgroundColor,
            textColor = textColor,
            borderColor = opaqueSurface
        )
    }
}
