package rocks.pkb.plektra.training

import android.content.Context
import android.content.SharedPreferences
import rocks.pkb.plektra.SettingsManager

/**
 * Consent to share typing-training sessions. It belongs to this installation: its preferences file
 * is excluded from Android backup, device transfer and Plektra's own settings export, so a new
 * device asks again.
 */
object TypingTrainingConsent {
    const val PREFERENCES = "typing_training_local"
    private const val KEY_SHARE_CONSENT = "share_consent_v2"

    /**
     * Former location in plektra_prefs, which Android backs up. No public build ever wrote it, so a
     * value found there is removed without being honoured: it may stem from another device.
     */
    internal const val LEGACY_KEY = "typing_training_share_consent_v2"

    fun isGiven(context: Context): Boolean {
        dropLegacyValue(context)
        return local(context).getBoolean(KEY_SHARE_CONSENT, false)
    }

    // Activities can overlap. A new consent must never restart an earlier share action.
    private val active = mutableSetOf<TypingTrainingUploader.Batch>()

    internal fun beginSharing(context: Context): TypingTrainingUploader.Batch? {
        if (!isGiven(context)) return null
        return TypingTrainingUploader.Batch().also { active.add(it) }
    }

    internal fun endSharing(batch: TypingTrainingUploader.Batch) {
        active.remove(batch)
    }

    fun give(context: Context) = setGiven(context, true)

    internal fun setGiven(context: Context, value: Boolean) {
        dropLegacyValue(context)
        if (!value) active.forEach { it.cancel() }
        local(context).edit().putBoolean(KEY_SHARE_CONSENT, value).apply()
    }

    private fun local(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    private fun dropLegacyValue(context: Context) {
        val legacy = SettingsManager.getPreferences(context)
        if (legacy.contains(LEGACY_KEY)) legacy.edit().remove(LEGACY_KEY).apply()
    }
}
