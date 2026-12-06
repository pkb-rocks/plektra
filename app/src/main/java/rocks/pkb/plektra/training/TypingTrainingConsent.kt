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

    /** Former location in plektra_prefs, which Android backs up; moved on first access. */
    internal const val LEGACY_KEY = "typing_training_share_consent_v2"

    fun isGiven(context: Context): Boolean {
        migrate(context)
        return local(context).getBoolean(KEY_SHARE_CONSENT, false)
    }

    fun give(context: Context) {
        local(context).edit().putBoolean(KEY_SHARE_CONSENT, true).apply()
    }

    private fun local(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    private fun migrate(context: Context) {
        val legacy = SettingsManager.getPreferences(context)
        if (!legacy.contains(LEGACY_KEY)) return
        if (legacy.getBoolean(LEGACY_KEY, false)) {
            local(context).edit().putBoolean(KEY_SHARE_CONSENT, true).commit()
        }
        legacy.edit().remove(LEGACY_KEY).apply()
    }
}
