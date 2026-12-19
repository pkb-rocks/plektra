package rocks.pkb.plektra

import android.app.Activity
import android.app.Application
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.util.TypedValue
import androidx.annotation.AttrRes
import rocks.pkb.plektra.inputmethod.DeviceSpecific
import java.lang.ref.WeakReference

/**
 * Keeps full-screen Plektra activities in upright portrait on fixed-portrait physical keyboard
 * devices (Unihertz Titan 2 Elite).
 */
internal object AppOrientationPolicy {
    private var registeredApplication: WeakReference<Application>? = null

    internal var portraitLockDetector: () -> Boolean = ::isPortraitLockedHardware

    private val lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
            applyIfNeeded(activity)
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            applyIfNeeded(activity)
        }

        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    fun register(application: Application) {
        if (registeredApplication?.get() === application) return
        registeredApplication?.get()?.unregisterActivityLifecycleCallbacks(lifecycleCallbacks)
        application.registerActivityLifecycleCallbacks(lifecycleCallbacks)
        registeredApplication = WeakReference(application)
    }

    fun shouldLockToPortrait(): Boolean = portraitLockDetector()

    internal fun applyIfNeeded(activity: Activity) {
        if (!shouldLockToPortrait()) return
        if (!isFullscreenOpaque(activity)) return
        if (activity.requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) {
            runCatching {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
        }
    }

    private fun isFullscreenOpaque(activity: Activity): Boolean =
        !hasBooleanThemeAttr(activity, android.R.attr.windowIsTranslucent) &&
            !hasBooleanThemeAttr(activity, android.R.attr.windowIsFloating) &&
            !hasBooleanThemeAttr(activity, android.R.attr.windowNoDisplay)

    private fun hasBooleanThemeAttr(activity: Activity, @AttrRes attr: Int): Boolean {
        val value = TypedValue()
        return activity.theme.resolveAttribute(attr, value, true) &&
            value.type in TypedValue.TYPE_FIRST_INT..TypedValue.TYPE_LAST_INT &&
            value.data != 0
    }

    private fun isPortraitLockedHardware(): Boolean =
        DeviceSpecific.isTitan2EliteDevice()

    internal fun resetForTests() {
        portraitLockDetector = ::isPortraitLockedHardware
    }
}
