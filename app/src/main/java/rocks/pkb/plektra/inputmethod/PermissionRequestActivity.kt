package rocks.pkb.plektra.inputmethod

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import rocks.pkb.plektra.ConsentDialog
import rocks.pkb.plektra.ConsentPurpose
import rocks.pkb.plektra.LocalizedComponentActivity
import rocks.pkb.plektra.PermissionExplanation
import rocks.pkb.plektra.R
import rocks.pkb.plektra.inputmethod.speech.SpeechProvider
import rocks.pkb.plektra.inputmethod.speech.SpeechSettings
import rocks.pkb.plektra.ui.theme.PlektraTheme

/** The IME cannot show a runtime permission prompt itself. Never start a recording here. */
class PermissionRequestActivity : LocalizedComponentActivity() {
    companion object {
        const val ACTION_PERMISSION_GRANTED = "rocks.pkb.plektra.PERMISSION_GRANTED"
        const val ACTION_PERMISSION_DENIED = "rocks.pkb.plektra.PERMISSION_DENIED"
    }

    private val request = registerForActivityResult(ActivityResultContracts.RequestPermission()) { finishRequest(it) }
    private lateinit var provider: SpeechProvider
    private var requesting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        provider = SpeechSettings.provider(this)
        if (savedInstanceState?.getString("provider")?.let { it != provider.name } == true ||
            provider == SpeechProvider.FUTO
        ) return finishRequest(false)
        requesting = savedInstanceState?.getBoolean("requesting") == true
        if (requesting) return
        val purpose = ConsentPurpose.forSpeech(provider)
        if (purpose != null && !purpose.granted(this)) {
            setContent {
                PlektraTheme {
                    ConsentDialog(purpose, false, onDismiss = { finishRequest(false) }) {
                        if (it) requestMicrophone() else finishRequest(false)
                    }
                }
            }
        } else if (hasMicrophone()) {
            finishRequest(true)
        } else {
            setContent {
                PlektraTheme {
                    PermissionExplanation(
                        R.string.consent_mic, if (provider.isCloud) R.string.consent_mic_cloud else R.string.consent_mic_system,
                        R.string.consent_continue, R.string.clicks_decline,
                        onDismiss = { finishRequest(false) }, onConfirm = ::requestMicrophone
                    )
                }
            }
        }
    }

    private fun hasMicrophone() = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    private fun requestMicrophone() {
        if (requesting) return
        if (hasMicrophone()) return finishRequest(true)
        requesting = true
        setContent { }
        request.launch(Manifest.permission.RECORD_AUDIO)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("provider", provider.name)
        outState.putBoolean("requesting", requesting)
        super.onSaveInstanceState(outState)
    }

    private fun finishRequest(granted: Boolean) {
        val accepted = granted && provider == SpeechSettings.provider(this) &&
            ConsentPurpose.forSpeech(provider)?.granted(this) != false
        sendBroadcast(Intent(if (accepted) ACTION_PERMISSION_GRANTED else ACTION_PERMISSION_DENIED).setPackage(packageName))
        finishAndRemoveTask()
    }
}
