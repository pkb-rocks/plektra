package rocks.pkb.plektra.inputmethod

import android.graphics.Rect
import android.graphics.Region
import android.inputmethodservice.InputMethodService

internal object ImeInsetsPolicy {
    fun applyRenderedContentInsets(
        insets: InputMethodService.Insets,
        bounds: Rect?,
        windowHeight: Int,
        curvedLeds: Region? = null
    ) {
        val visible = bounds?.takeIf { it.width() > 0 && it.height() > 0 }
        insets.contentTopInsets = visible?.top ?: windowHeight
        insets.visibleTopInsets = insets.contentTopInsets
        insets.touchableInsets = InputMethodService.Insets.TOUCHABLE_INSETS_REGION
        if (visible == null) insets.touchableRegion.setEmpty()
        else {
            insets.touchableRegion.set(visible)
            if (curvedLeds != null) insets.touchableRegion.op(curvedLeds, Region.Op.UNION)
        }
    }

}
