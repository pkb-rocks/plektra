package rocks.pkb.plektra.inputmethod.bar

import android.view.View
import android.view.ViewGroup
import rocks.pkb.plektra.inputmethod.KeyboardBarGeometry

/** The view that owns the keyboard bar's geometry; key surfaces ask it for their shape. */
internal interface BarChrome {
    val geometry: KeyboardBarGeometry
    /** Bottom of keyboard content, excluding Android's caption and navigation padding. */
    val contentBottom: Int

    companion object {
        /** The nearest bar chrome above [view], as a view group, or null outside a bar. */
        fun of(view: View): ViewGroup? {
            var ancestor = view.parent
            while (ancestor != null && ancestor !is BarChrome) ancestor = ancestor.parent
            return ancestor as? ViewGroup
        }
    }
}
