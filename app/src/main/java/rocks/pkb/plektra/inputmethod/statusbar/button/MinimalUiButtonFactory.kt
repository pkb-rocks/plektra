package rocks.pkb.plektra.inputmethod.statusbar.button

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.RotateDrawable
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import rocks.pkb.plektra.R
import rocks.pkb.plektra.inputmethod.statusbar.ButtonCreationResult
import rocks.pkb.plektra.inputmethod.statusbar.ButtonState
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarCallbacks
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarButtonStyles

/**
 * Factory for creating the Slim presentation toggle button.
 */
class MinimalUiButtonFactory : StatusBarButtonFactory {

    override fun create(context: Context, size: Int, callbacks: StatusBarCallbacks): ButtonCreationResult {
        val button = ImageView(context).apply {
            setImageResource(R.drawable.ic_minimal_ui_24)
            setColorFilter(Color.WHITE)
            contentDescription = context.getString(R.string.status_bar_button_minimal_ui_description)
            setStateDescriptionIfChanged(this, context.getString(R.string.status_bar_state_off))
            background = StatusBarButtonStyles.createButtonDrawable(size)
            scaleType = ImageView.ScaleType.CENTER
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                callbacks.onMinimalUiToggleRequested?.invoke()
            }
        }
        button.setTag(R.id.tag_minimal_ui_state, MinimalUiStateHolder(baseHeightPx = size))
        return ButtonCreationResult(view = button)
    }

    override fun update(view: View, state: ButtonState) {
        if (state !is ButtonState.MinimalUiState) return
        val button = view as? ImageView ?: return
        val stateHolder = view.getTag(R.id.tag_minimal_ui_state) as? MinimalUiStateHolder ?: return
        stateHolder.isActive = state.isActive

        val heightPx = if (button.height > 0) button.height else stateHolder.baseHeightPx
        val background = if (state.isActive) {
            StatusBarButtonStyles.createButtonDrawable(
                heightPx,
                normalColor = StatusBarButtonStyles.PRESSED_BLUE,
                pressedColor = StatusBarButtonStyles.PRESSED_BLUE
            )
        } else {
            StatusBarButtonStyles.createButtonDrawable(heightPx)
        }
        button.background = background
        // Only the icon turns over; turning the view would turn its surface as well.
        button.rotation = 0f
        val icon = if (state.isActive) RotateDrawable().apply {
            drawable = ContextCompat.getDrawable(button.context, R.drawable.ic_minimal_ui_24)
            fromDegrees = 180f
            toDegrees = 180f
        } else ContextCompat.getDrawable(button.context, R.drawable.ic_minimal_ui_24)
        if (stateHolder.iconActive != state.isActive) {
            stateHolder.iconActive = state.isActive
            button.setImageDrawable(icon)
        }
        setStateDescriptionIfChanged(
            button,
            button.context.getString(
                if (state.isActive) R.string.status_bar_state_on else R.string.status_bar_state_off
            )
        )
    }

    private fun setStateDescriptionIfChanged(view: View, stateDescription: String) {
        if (ViewCompat.getStateDescription(view)?.toString() == stateDescription) {
            return
        }
        ViewCompat.setStateDescription(view, stateDescription)
    }

    private data class MinimalUiStateHolder(
        val baseHeightPx: Int,
        var isActive: Boolean = false,
        var iconActive: Boolean = false
    )
}
