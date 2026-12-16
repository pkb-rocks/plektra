package rocks.pkb.plektra

import android.content.Context
import java.io.File
import java.io.IOException
import rocks.pkb.plektra.inputmethod.speech.SpeechProvider
import rocks.pkb.plektra.training.TypingTrainingConsent

/** One decision per use. These grants never travel in Android or Plektra backups. */
internal enum class ConsentPurpose(
    val title: Int,
    val disclosure: Int,
    private val marker: String? = null,
    val keyFilter: Boolean = false
) {
    CLICKS(R.string.clicks_launcher_interception_title, R.string.clicks_disclosure_body,
        "clicks-key-filter-consent-v1", true),
    EDITING(R.string.mac_command_title, R.string.mac_command_disclosure,
        "mac-key-filter-consent-v1", true),
    LAUNCHER(R.string.consent_launcher_title, R.string.consent_launcher_body,
        "launcher-key-filter-consent-v1", true),
    OPENAI(R.string.consent_openai_title, R.string.consent_openai_body, "dictation-openai-v1"),
    OPENROUTER(R.string.consent_router_title, R.string.consent_router_body, "dictation-openrouter-v1"),
    TRAINING(R.string.typing_training_share_consent_title, R.string.typing_training_share_consent_text);

    // The IME and the bound service run in the same process, on the main thread.
    var onChange: ((Boolean) -> Unit)? = null

    private fun file(context: Context) = File(context.noBackupFilesDir, requireNotNull(marker))

    fun granted(context: Context): Boolean {
        if (keyFilter && !BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) return false
        if (this == TRAINING) return TypingTrainingConsent.isGiven(context)
        return file(context).isFile || ((this == EDITING || this == LAUNCHER) && combined(context).isFile)
    }

    fun setGranted(context: Context, granted: Boolean): Boolean {
        if (keyFilter && !BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) return false
        try {
            if (this == TRAINING) {
                TypingTrainingConsent.setGiven(context, granted)
            } else {
                // Older v2 grants covered both purposes. Split only on withdrawal, preserving the
                // other use first. Never infer launcher consent from the original editing marker.
                if (!granted && (this == EDITING || this == LAUNCHER) && combined(context).isFile) {
                    val other = if (this == EDITING) LAUNCHER else EDITING
                    other.file(context).createNewFile()
                    if (!other.file(context).isFile || !combined(context).delete()) return false
                }
                if (granted) file(context).createNewFile() else file(context).delete()
            }
            if (granted(context) != granted) return false
        } catch (_: IOException) {
            return false
        }
        onChange?.invoke(granted)
        return true
    }

    fun speechLink(): String = when (this) {
        OPENAI -> SettingLinkIds.OPENAI_AUDIO
        OPENROUTER -> SettingLinkIds.ROUTER_AUDIO
        else -> error("Not a speech provider")
    }

    companion object {
        private fun combined(context: Context) = File(context.noBackupFilesDir, "mac-key-filter-consent-v2")

        fun forSpeech(provider: SpeechProvider): ConsentPurpose? = when (provider) {
            SpeechProvider.OPENAI -> OPENAI
            SpeechProvider.OPENROUTER -> OPENROUTER
            SpeechProvider.SYSTEM, SpeechProvider.FUTO -> null
        }
    }
}

internal val ClicksAccessibilityConsent = ConsentPurpose.CLICKS
internal val MacAccessibilityConsent = ConsentPurpose.EDITING
