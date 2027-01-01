package rocks.pkb.plektra.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import rocks.pkb.plektra.BuildConfig
import rocks.pkb.plektra.R
import rocks.pkb.plektra.inputmethod.NotificationHelper

@Serializable
internal data class PlayStatus(val version: Int, val stable: String, val nightly: String) {
    fun forChannel(channel: String): String? {
        val states = setOf("active", "pending", "off")
        if (version != 1 || stable !in states || nightly !in states) return null
        return when (channel) {
            "stable" -> stable
            "nightly" -> nightly
            else -> null
        }
    }
}

internal object EarlyAccess {
    private const val NAME = "play_early_access_2701"
    private const val DAY = 86_400_000L
    private const val LIFETIME = 21 * DAY
    private const val END = "ended"
    // The previous debug build recorded the install date in "start", even while pending.
    private val activationKey = "active_since_" + BuildConfig.RELEASE_CHANNEL
    private const val LAST = "last_day"
    // Retain the old key only for expiring notifications from earlier builds.
    private const val NOTIFICATION_UNTIL = "visible_until"
    private const val STATUS_URL = "https://pkb.rocks/play-status-v1.json"
    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(10, TimeUnit.SECONDS).build()
    }
    private val showing = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = showing
    val url = "https://pkb.rocks/?channel=${BuildConfig.RELEASE_CHANNEL}#google-play"
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var refresh: Runnable? = null

    private fun prefs(context: Context) = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun schedule(context: Context) {
        val now = System.currentTimeMillis()
        if (!eligible(context, now, fromWorker = true)) return
        refreshVisibility(context, now)
        // No network constraint: the worker must still expire the campaign when offline.
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            NAME, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<EarlyAccessWorker>(12, TimeUnit.HOURS).build()
        )
    }

    // Handler delays use uptime. Revalidate wall-clock deadlines on every resume,
    // even if the worker has been deferred by Doze. This never starts a request.
    @Synchronized
    fun refreshVisibility(context: Context, now: Long = System.currentTimeMillis()) {
        val state = prefs(context)
        clearTimer()
        if (!eligible(context, now)) {
            showing.value = false
            return
        }
        val notificationUntil = state.getLong(NOTIFICATION_UNTIL, 0)
        if (notificationUntil != 0L && notificationUntil - now !in 1..DAY / 2) {
            state.edit().remove(NOTIFICATION_UNTIL).apply()
            context.getSystemService(NotificationManager::class.java).cancel(NAME, 0)
        }

        // The link is available offline and while pending. Only a confirmed activation
        // starts the campaign clock, independently of notification delivery.
        showing.value = true
        if (!state.contains(activationKey)) return
        val remaining = LIFETIME - (now - state.getLong(activationKey, now))
        val app = context.applicationContext
        refresh = Runnable { refreshVisibility(app) }.also { handler.postDelayed(it, remaining) }
    }

    private fun clearTimer() {
        refresh?.let { handler.removeCallbacks(it) }
        refresh = null
    }

    @Synchronized
    fun dismiss(context: Context) {
        prefs(context).edit().putBoolean(END, true).remove(NOTIFICATION_UNTIL).apply()
        cancelCampaign(context)
    }

    // WorkManager and preferences can be restored independently.
    private fun cancelCampaign(context: Context) {
        clearTimer()
        showing.value = false
        context.getSystemService(NotificationManager::class.java).cancel(NAME, 0)
        WorkManager.getInstance(context).cancelUniqueWork(NAME)
    }

    @Synchronized
    private fun eligible(context: Context, now: Long, fromWorker: Boolean = false): Boolean {
        val state = prefs(context)
        if (state.getBoolean(END, false)) {
            if (fromWorker) cancelCampaign(context)
            return false
        }
        // Pending and offline polls do not start the campaign. Each channel has its own
        // package and clock. Once active, later outages never move this deadline.
        val start = state.getLong(activationKey, now)
        if (!shouldUseGithubUpdateChecks(context) || now - start >= LIFETIME) {
            dismiss(context)
            return false
        }
        return true
    }

    internal fun check(
        context: Context,
        now: () -> Long = System::currentTimeMillis,
        fetch: () -> String? = ::readStatus
    ) {
        if (!eligible(context, now(), fromWorker = true)) return
        val status = try {
            fetch()?.let { Json.decodeFromString<PlayStatus>(it).forChannel(BuildConfig.RELEASE_CHANNEL) }
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        }
        // Never undo a dismissal or an installer change during the network request.
        synchronized(this) {
            val time = now()
            if (!eligible(context, time)) return
            if (status == "off") return dismiss(context)
            val state = prefs(context)
            val active = status == "active"
            val start = state.getLong(activationKey, time)
            if (active && !state.contains(activationKey)) {
                if (!state.edit().putLong(activationKey, time).remove("start").commit()) return
            }
            refreshVisibility(context, time)
            if (!active) {
                context.getSystemService(NotificationManager::class.java).cancel(NAME, 0)
                return
            }
            // A clock correction must neither hide the link nor create a day-zero reminder.
            if (time < start) return
            val day = ((time - start) / DAY).toInt()
            if (day !in setOf(0, 3, 7) || day <= state.getInt(LAST, -1)) return
            val until = minOf(start + LIFETIME, time + DAY / 2)
            // Consume this slot before posting, including when permission is missing.
            if (state.edit().putInt(LAST, day).putLong(NOTIFICATION_UNTIL, until).commit() &&
                NotificationHelper.hasNotificationPermission(context)
            ) {
                notify(context, until - time)
            }
        }
    }

    private fun readStatus(): String? {
        val request = Request.Builder().url(STATUS_URL).header("Cache-Control", "no-cache").build()
        client.newCall(request).execute().use { response ->
            if (response.code != 200) return null
            val source = response.body?.source() ?: return null
            if (source.request(1025)) return null
            return source.readUtf8()
        }
    }

    private fun notify(context: Context, timeout: Long) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel(
            NAME, context.getString(R.string.early_access_notification_channel), NotificationManager.IMPORTANCE_LOW
        ))
        val open = PendingIntent.getActivity(context, 0, Intent(Intent.ACTION_VIEW, Uri.parse(url)), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getBroadcast(context, 0, Intent(context, EarlyAccessDismissReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        val body = context.getString(R.string.early_access_notification_body)
        val notification = NotificationCompat.Builder(context, NAME)
            .setSmallIcon(R.drawable.plektra_open_monochrome_24)
            .setContentTitle(context.getString(R.string.early_access_notification_title))
            .setContentText(body).setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open).setAutoCancel(true).setTimeoutAfter(timeout)
            .addAction(0, context.getString(R.string.early_access_dismiss), stop)
            .build()
        try {
            manager.notify(NAME, 0, notification)
        } catch (_: SecurityException) {
            // The user revoked permission between the check and delivery.
        }
    }
}

class EarlyAccessWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        EarlyAccess.check(applicationContext)
        return Result.success()
    }
}

class EarlyAccessDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = EarlyAccess.dismiss(context)
}
