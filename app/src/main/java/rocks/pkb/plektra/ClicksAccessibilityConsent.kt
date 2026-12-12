package rocks.pkb.plektra

import android.content.Context
import java.io.File
import java.io.IOException

/** Installation-local consent. The settings UI and bound service run on the main thread. */
internal object ClicksAccessibilityConsent {
    private fun marker(context: Context) =
        File(context.noBackupFilesDir, "clicks-key-filter-consent-v1")

    fun granted(context: Context): Boolean =
        BuildConfig.ENABLE_ACCESSIBILITY_SERVICE && marker(context).isFile

    // Android may already have bound the service, e.g. after an update or a system-settings visit.
    var onChange: ((Boolean) -> Unit)? = null

    fun setGranted(context: Context, granted: Boolean): Boolean {
        if (!BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) return false
        val file = marker(context)
        try {
            if (granted) file.createNewFile() else file.delete()
            if (file.isFile != granted) return false
        } catch (_: IOException) {
            return false
        }
        onChange?.invoke(granted)
        return true
    }
}
