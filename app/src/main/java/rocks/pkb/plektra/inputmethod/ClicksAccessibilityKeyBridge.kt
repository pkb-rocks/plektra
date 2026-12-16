package rocks.pkb.plektra.inputmethod

import android.view.KeyEvent

/** Connects the optional system key filter to the currently active Plektra input method. */
internal object ClicksAccessibilityKeyBridge {
    interface Target {
        fun hasActiveEditor(): Boolean = false
        fun dispatchMacCommand(event: KeyEvent): Boolean = false
        fun dispatchClicksAccessibilityKeyEvent(event: KeyEvent): Boolean
        fun dispatchClicksDirectAction(action: ClicksButtonDirectAction): Boolean
        fun cancelClicksKeys(deviceId: Int?)
    }

    @Volatile
    private var target: Target? = null

    var onEditorClosed: (() -> Unit)? = null

    fun endEditor(target: Target) {
        if (this.target !== target) return
        target.cancelClicksKeys(null)
        onEditorClosed?.invoke()
    }

    fun cancel(deviceId: Int? = null) {
        target?.cancelClicksKeys(deviceId)
    }

    fun register(target: Target) {
        this.target?.takeIf { it !== target }?.let(::endEditor)
        this.target = target
    }

    fun unregister(target: Target) {
        if (this.target === target) {
            endEditor(target)
            this.target = null
        }
    }

    fun hasActiveEditor(): Boolean = target?.hasActiveEditor() == true

    fun dispatchMacCommand(event: KeyEvent): Boolean = target?.dispatchMacCommand(event) == true

    fun dispatch(event: KeyEvent): Boolean =
        target?.dispatchClicksAccessibilityKeyEvent(event) == true

    fun dispatch(action: ClicksButtonDirectAction): Boolean =
        target?.dispatchClicksDirectAction(action) == true
}
