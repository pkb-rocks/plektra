package rocks.pkb.plektra.core.suggestions

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import java.security.MessageDigest
import java.util.UUID

/**
 * One veto per concrete, case-sensitive word pair and input session. The first personal
 * veto leaves only a counter, so a second independent undo can confirm the exception.
 * Keep these fingerprints out of the word dictionaries, exports and Android backups.
 */
class AutoReplaceExceptions internal constructor(
    private val storage: () -> Context? = { null }
) {
    companion object {
        internal const val FILE = "auto_replace_exceptions_local"
        private const val SALT = "salt"
        private var resetGeneration = 0L

        private fun preferences(context: Context): SharedPreferences =
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

        internal fun reset(context: Context) {
            synchronized(this) {
                preferences(context).edit().clear().apply()
                resetGeneration++
            }
        }
    }

    private val rejected = mutableSetOf<String>()
    private var generation = resetGeneration
    private val sessionSalt = UUID.randomUUID().toString()

    internal fun finishSession() {
        rejected.clear()
    }

    private fun fingerprint(salt: String, original: String, replacement: String): String {
        val bytes = "$salt:${original.length}:$original$replacement".toByteArray()
        return Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes), Base64.NO_WRAP)
    }

    private fun checkReset() {
        if (generation != resetGeneration) {
            finishSession()
            generation = resetGeneration
        }
    }

    internal fun blocks(original: String, replacement: String, personalized: Boolean): Boolean =
        synchronized(Companion) {
            checkReset()
            if (rejected.isNotEmpty() && fingerprint(sessionSalt, original, replacement) in rejected) return true
            if (!personalized) return false
            val prefs = storage()?.let { preferences(it) } ?: return false
            val salt = prefs.getString(SALT, null) ?: return false
            prefs.getInt(fingerprint(salt, original, replacement), 0) >= 2
        }

    internal fun reject(original: String, replacement: String, personalized: Boolean) {
        synchronized(Companion) {
            checkReset()
            if (!rejected.add(fingerprint(sessionSalt, original, replacement)) || !personalized) return
            val prefs = storage()?.let { preferences(it) } ?: return
            val salt = prefs.getString(SALT, null) ?: UUID.randomUUID().toString()
            val key = fingerprint(salt, original, replacement)
            prefs.edit().putString(SALT, salt).putInt(key, (prefs.getInt(key, 0) + 1).coerceAtMost(2)).apply()
        }
    }
}
