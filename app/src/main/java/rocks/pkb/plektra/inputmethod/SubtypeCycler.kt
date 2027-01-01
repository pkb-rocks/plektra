package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.content.res.AssetManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import android.widget.Toast
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils.localeString
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils.setInputMethodAndSubtypeCompat
import rocks.pkb.plektra.data.layout.LayoutFileStore
import rocks.pkb.plektra.SettingsManager
import java.util.Locale

/**
 * Utility class for cycling between IME subtypes.
 * Can be used both from keyboard shortcuts (Ctrl+Space) and UI buttons.
 */
object SubtypeCycler {
    private const val TAG = "SubtypeCycler"
    private var unifiedSubtypeToast: Toast? = null
    
    /**
     * Cycles to the next IME subtype.
     * 
     * @param context The context (typically the InputMethodService)
     * @param imeServiceClass The class of the IME service (for identifying the IME)
     * @param assets AssetManager to read layout mappings
     * @param showToast If true, shows a toast with the new subtype name and layout
     * @return true if the subtype was changed, false otherwise
     */
    fun cycleToNextSubtype(
        context: Context,
        imeServiceClass: Class<*>,
        assets: AssetManager,
        showToast: Boolean = true
    ): Boolean {
        return cycleSubtype(context, imeServiceClass, assets, showToast, backwards = false)
    }

    fun cycleToPreviousSubtype(context: Context, imeServiceClass: Class<*>, assets: AssetManager,
                               showToast: Boolean = true): Boolean =
        cycleSubtype(context, imeServiceClass, assets, showToast, backwards = true)

    // A service owns one sequence. Android can acknowledge several successful
    // requests after the user has already stepped past the intermediate layouts.
    internal class Sequence(
        private val handler: Handler,
        private val live: () -> InputMethodSubtype?,
        private val applySubtype: (InputMethodSubtype) -> Unit,
    ) {
        private companion object {
            const val ACK_WINDOW_MS = 2_000L
        }

        private var origin: InputMethodSubtype? = null
        private var target: InputMethodSubtype? = null
        // Android may apply EN → DE → EN → DE one step at a time. Keep a
        // count per language until settlement, including acknowledged steps.
        private val requested = mutableMapOf<InputMethodSubtype, Int>()
        private var appliedTarget = false
        private var requestedAt = 0L
        private var unconfirmedPicker: InputMethodSubtype? = null

        // An intermediate system update can also be the user's final picker
        // choice. If no later confirmation arrives, follow the settled system.
        private val reconcile = Runnable {
            val current = live()
            val belongsToSequence = current == origin || current in requested || current == unconfirmedPicker
            if (belongsToSequence && current != null) settle(current) else clearPending()
        }

        private fun settle(subtype: InputMethodSubtype) {
            val alreadyApplied = appliedTarget && subtype == target
            clearPending()
            if (!alreadyApplied) applySubtype(subtype)
        }

        fun onPickerOpening() {
            // The picker can intentionally revisit any previous step. Keep
            // only the final request so cancellation still reconciles it.
            val latest = target ?: return
            requested.clear()
            requested[latest] = 1
        }

        fun clearPending() {
            handler.removeCallbacks(reconcile)
            target = null
            appliedTarget = false
            unconfirmedPicker = null
            origin = null
            requested.clear()
        }

        // Android may coalesce callbacks. Stop relying on an unconfirmed target
        // after a quiet interval, without delaying any individual key press.
        private fun recent(): Boolean =
            requestedAt != 0L && android.os.SystemClock.uptimeMillis() - requestedAt < ACK_WINDOW_MS

        fun current(live: InputMethodSubtype?, enabled: List<InputMethodSubtype>): InputMethodSubtype? {
            val latest = target ?: return live
            // The system can switch before its callback arrives. Keep the
            // previous steps until that callback or a settled system choice.
            if (recent() && latest in enabled && (live == null || live == origin || live in requested)) {
                return latest
            }
            clearPending()
            return live
        }

        fun requested(
            from: InputMethodSubtype?,
            next: InputMethodSubtype,
            liveBefore: InputMethodSubtype? = from
        ) {
            handler.removeCallbacks(reconcile)
            // Only a live transition confirms synchronous application. A
            // reversal can land on the still unchanged system language.
            if (target != null && liveBefore != next && live() == next) clearPending()
            unconfirmedPicker = null
            if (target == null) origin = from
            requested[next] = (requested[next] ?: 0) + 1
            appliedTarget = false
            target = next
            requestedAt = android.os.SystemClock.uptimeMillis()
            // Switching back to a live intermediate step may produce no
            // callback at all. Still update the dictionaries after it settles.
            handler.postAtTime(reconcile, requestedAt + ACK_WINDOW_MS)
        }

        fun onChanged(observed: InputMethodSubtype) {
            // EN -> DE -> EN -> DE can report DE before the intervening EN.
            // A stale callback can arrive even after the last request has expired.
            if (requestedAt != 0L && live()?.let { it != observed } == true) {
                // A picker callback can also precede the system update. Recheck
                // once, without extending the deadline of an active key sequence.
                unconfirmedPicker = observed
                if (target == null) {
                    handler.removeCallbacks(reconcile)
                    handler.postDelayed(reconcile, ACK_WINDOW_MS)
                }
                return
            }
            val outstanding = requested[observed]
            if (recent() && outstanding != null) {
                if (outstanding > 0) requested[observed] = outstanding - 1
                if (observed != target) return
                // The first matching step may also be the only callback if
                // Android coalesces requests. Apply now, protect the next tap
                // until the remaining steps arrive or the system settles.
                if (outstanding > 1) {
                    if (!appliedTarget) {
                        appliedTarget = true
                        applySubtype(observed)
                    }
                    return
                }
            }
            settle(observed)
        }
    }

    internal fun cycleSubtype(
        context: Context,
        imeServiceClass: Class<*>,
        assets: AssetManager,
        showToast: Boolean,
        backwards: Boolean,
        sequence: Sequence? = null,
        applyLayout: (String) -> Unit = {}
    ): Boolean {
        return try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                ?: return false
            
            val liveSubtype = imm.currentInputMethodSubtype
            
            // Get our IME info by searching for package and service name
            val packageName = context.packageName
            val serviceName = imeServiceClass.name
            
            val inputMethodInfo = imm.getInputMethodList().firstOrNull { info ->
                info.packageName == packageName && 
                info.serviceName == serviceName
            } ?: run {
                Log.w(TAG, "IME not found: package=$packageName, service=$serviceName")
                // Log all available IMEs for debugging
                val allImes = imm.getInputMethodList()
                Log.d(TAG, "Available IMEs:")
                allImes.forEach { ime ->
                    Log.d(TAG, "  - ID: ${ime.id}, Package: ${ime.packageName}, Service: ${ime.serviceName}")
                }
                return false
            }
            
            val imeId = inputMethodInfo.id
            Log.d(TAG, "Found IME: $imeId")
            
            // Get all enabled subtypes
            val enabledSubtypes = getCycleableSubtypes(
                context = context,
                assets = assets,
                subtypes = imm.getEnabledInputMethodSubtypeList(inputMethodInfo, true)
            )
            if (enabledSubtypes.isEmpty()) {
                Log.w(TAG, "No subtypes available for cycling")
                return false
            }
            
            val currentSubtype = sequence?.current(liveSubtype, enabledSubtypes) ?: liveSubtype
            val currentIndex = enabledSubtypes.indexOfFirst { subtype ->
                subtype.localeString() == currentSubtype?.localeString() && 
                subtype.extraValue == currentSubtype?.extraValue
            }
            
            // Get next subtype (cycle to first if at end)
            val nextIndex = if (currentIndex < 0) {
                if (backwards) enabledSubtypes.lastIndex else 0
            } else {
                Math.floorMod(currentIndex + if (backwards) -1 else 1, enabledSubtypes.size)
            }
            val nextSubtype = enabledSubtypes[nextIndex]
            val nextLayout = resolveSubtypeCycleLayout(assets, context, nextSubtype)
            
            // Try to switch using setInputMethodAndSubtype
            // This requires the IME window token, which may not always be available
            val result = trySwitchSubtype(imm, imeId, nextSubtype, context)
            
            if (result) {
                sequence?.requested(currentSubtype, nextSubtype, liveSubtype)
                SettingsManager.setKeyboardLayout(context, nextLayout)
                applyLayout(nextLayout)
                if (showToast) {
                    showUnifiedSubtypeToast(context, nextSubtype, assets, nextLayout)
                }
                Log.d(TAG, "Switched to subtype: ${nextSubtype.localeString()}")
            } else {
                Log.w(TAG, "Could not switch subtype using setInputMethodAndSubtype")
                // Note: switchToNextInputMethod requires an IBinder token and switches between IMEs,
                // not subtypes. For now, we return false if we can't switch using setInputMethodAndSubtype
                return false
            }
            
            result
        } catch (e: Exception) {
            Log.e(TAG, "Error cycling to next subtype", e)
            false
        }
    }
    
    /**
     * Attempts to switch to the specified subtype using setInputMethodAndSubtype.
     * This method requires the IME window token, which may not always be available.
     */
    private fun trySwitchSubtype(
        imm: InputMethodManager,
        imeId: String,
        subtype: InputMethodSubtype,
        context: Context
    ): Boolean {
        return try {
            // Try to get the IME token from the current window
            // This works when the IME is active
            val imeService = context as? android.inputmethodservice.InputMethodService
            val token = imeService?.window?.window?.attributes?.token
            
            if (token != null) {
                setInputMethodAndSubtypeCompat(imm, token, imeId, subtype)
                true
            } else {
                // Token not available
                Log.w(TAG, "IME window token not available")
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error switching subtype", e)
            false
        }
    }
    
    /** Shows layout, primary language, and optional additional suggestion languages. */
    private fun showUnifiedSubtypeToast(context: Context, subtype: InputMethodSubtype, assets: AssetManager, layoutName: String) {
        Handler(Looper.getMainLooper()).post {
            try {
                val layoutMetadata = try {
                    LayoutFileStore.getLayoutMetadataFromAssets(assets, layoutName)
                        ?: LayoutFileStore.getLayoutMetadata(context, layoutName)
                } catch (e: Exception) {
                    Log.w(TAG, "Error getting layout metadata", e)
                    null
                }

                val layoutDisplayName = layoutMetadata?.name
                    ?.substringBefore('|')
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: layoutName
                val primaryLanguage = languageAbbreviation(subtype.localeString())
                val additionalLanguages = SettingsManager
                    .getAdditionalSuggestionLocalesForInputStyle(
                        context,
                        subtype.localeString(),
                        layoutName
                    )
                    .map(::languageAbbreviation)
                    .filterNot { it == primaryLanguage }
                    .distinct()
                val languages = if (additionalLanguages.isEmpty()) {
                    primaryLanguage
                } else {
                    "$primaryLanguage + ${additionalLanguages.joinToString(", ")}"
                }
                val toastText = if ('(' in layoutDisplayName) {
                    "$layoutDisplayName, $languages"
                } else {
                    "$layoutDisplayName ($languages)"
                }
                unifiedSubtypeToast?.cancel()
                unifiedSubtypeToast = Toast.makeText(
                    context.applicationContext,
                    toastText,
                    Toast.LENGTH_SHORT
                )
                unifiedSubtypeToast?.show()
            } catch (e: Exception) {
                // Fallback: use locale if display name fails
                val locale = subtype.localeString().ifBlank { "Unknown" }
                unifiedSubtypeToast?.cancel()
                unifiedSubtypeToast = Toast.makeText(
                    context.applicationContext,
                    locale,
                    Toast.LENGTH_SHORT
                )
                unifiedSubtypeToast?.show()
                Log.e(TAG, "Error showing unified subtype toast, using locale fallback", e)
            }
        }
    }

    private fun languageAbbreviation(locale: String): String = locale
        .trim()
        .replace('_', '-')
        .substringBefore('-')
        .ifBlank { "?" }
        .uppercase(Locale.ROOT)

    fun getCycleableSubtypes(
        context: Context,
        assets: AssetManager,
        subtypes: List<InputMethodSubtype>
    ): List<InputMethodSubtype> {
        val seen = mutableSetOf<String>()
        val isHidden = SettingsManager.hiddenSubtypeFilter(context)
        return subtypes.filter { subtype ->
            val locale = subtype.localeString()
            val layout = resolveSubtypeCycleLayout(assets, context, subtype)
            val hiddenSystemLocale =
                isHidden(locale, layout, AdditionalSubtypeUtils.isAdditionalSubtype(subtype))
            !hiddenSystemLocale && seen.add("$locale:$layout")
        }
    }

    fun resolveSubtypeCycleLayout(
        assets: AssetManager,
        context: Context,
        subtype: InputMethodSubtype?
    ): String {
        if (subtype != null) {
            val layoutFromSubtype = AdditionalSubtypeUtils.getKeyboardLayoutFromSubtype(subtype)
            if (!layoutFromSubtype.isNullOrEmpty()) {
                return layoutFromSubtype
            }
            val locale = subtype.localeString().ifBlank { "en_US" }
            return AdditionalSubtypeUtils.getLayoutForLocale(assets, locale, context)
        }

        return SettingsManager.getKeyboardLayout(context)
    }
    
    /**
     * Gets the current subtype display name.
     */
    fun getCurrentSubtypeName(context: Context): String? {
        return try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            val currentSubtype = imm?.currentInputMethodSubtype ?: return null
            
            val appInfo = context.packageManager.getApplicationInfo(context.packageName, 0)
            currentSubtype.getDisplayName(
                context,
                context.packageName,
                appInfo
            )?.toString()
        } catch (e: Exception) {
            Log.e(TAG, "Error getting current subtype name", e)
            null
        }
    }
    
    /**
     * Gets all available subtypes for the IME.
     */
    fun getAvailableSubtypes(
        context: Context,
        imeServiceClass: Class<*>
    ): List<InputMethodSubtype> {
        return try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                ?: return emptyList()
            
            val packageName = context.packageName
            val serviceName = imeServiceClass.name
            
            val inputMethodInfo = imm.getInputMethodList().firstOrNull { info ->
                info.packageName == packageName && 
                info.serviceName == serviceName
            } ?: return emptyList()
            
            getCycleableSubtypes(context, context.assets,
                imm.getEnabledInputMethodSubtypeList(inputMethodInfo, true))
        } catch (e: Exception) {
            Log.e(TAG, "Error getting available subtypes", e)
            emptyList()
        }
    }
}
