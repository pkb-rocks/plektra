package rocks.pkb.plektra.inputmethod

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.lang.ref.WeakReference

/**
 * Tracks whether [QuickLauncherActivity] is the foreground activity of this process so the IME
 * can suppress nav mode inside the QuickLauncher overlay without altering its key rules.
 */
internal object QuickLauncherSession {
    interface Listener {
        fun onQuickLauncherEntered()
        fun onQuickLauncherExited()
    }

    private var registeredApplication: WeakReference<Application>? = null
    private var activeActivity: WeakReference<QuickLauncherActivity>? = null
    private var listener: Listener? = null

    private val lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit

        override fun onActivityResumed(activity: Activity) {
            if (activity is QuickLauncherActivity) {
                activeActivity = WeakReference(activity)
                listener?.onQuickLauncherEntered()
            }
        }

        override fun onActivityPaused(activity: Activity) {
            if (activity is QuickLauncherActivity && activeActivity?.get() === activity) {
                activeActivity = null
                listener?.onQuickLauncherExited()
            }
        }

        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

        override fun onActivityDestroyed(activity: Activity) {
            if (activity is QuickLauncherActivity && activeActivity?.get() === activity) {
                activeActivity = null
                listener?.onQuickLauncherExited()
            }
        }
    }

    fun register(application: Application) {
        if (registeredApplication?.get() === application) return
        registeredApplication?.get()?.unregisterActivityLifecycleCallbacks(lifecycleCallbacks)
        application.registerActivityLifecycleCallbacks(lifecycleCallbacks)
        registeredApplication = WeakReference(application)
    }

    fun registerListener(listener: Listener) {
        this.listener = listener
    }

    fun unregisterListener(listener: Listener) {
        if (this.listener === listener) {
            this.listener = null
        }
    }

    fun isForeground(): Boolean {
        val activity = activeActivity?.get() ?: return false
        return !activity.isFinishing && !activity.isDestroyed
    }

    /**
     * Matches Plektra's QuickLauncher overlay: [QuickLauncherActivity] is active in this process
     * and the IME target belongs to our own package (or has not reported another package).
     */
    fun isQuickLauncherTarget(ownPackageName: String, targetPackageName: String?): Boolean {
        if (!isForeground()) return false
        return targetPackageName == null || targetPackageName == ownPackageName
    }

    internal fun resetForTests() {
        activeActivity = null
        listener = null
    }
}
