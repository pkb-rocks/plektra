package rocks.pkb.plektra.update

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.io.IOException
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rocks.pkb.plektra.BuildConfig

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EarlyAccessTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val state get() = app.getSharedPreferences("play_early_access_2701", Context.MODE_PRIVATE)
    private val start = System.currentTimeMillis()
    private val activation = "active_since_" + BuildConfig.RELEASE_CHANNEL
    private val day = 86_400_000L
    private var calls = 0

    @Before fun init() {
        if (!androidx.work.WorkManager.isInitialized()) {
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        }
        state.edit().clear().putLong("start", start).commit()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun check(days: Int, status: String = "active") {
        EarlyAccess.check(app, { start + days * day }) {
            calls++
            """{"version":1,"stable":"$status","nightly":"$status"}"""
        }
    }

    @Test fun offlineUpgradeShowsLinkBeforeWorkerWithoutUsingLegacyStartOrReminderSlots() {
        state.edit().putLong("start", start - 60 * day).putLong("visible_until", 0).commit()
        EarlyAccess.refreshVisibility(app, start)
        assertEquals(BuildConfig.ENABLE_GITHUB_UPDATE_CHECKS, EarlyAccess.visible.value)
        EarlyAccess.check(app, { start }) { throw java.net.SocketTimeoutException() }
        assertEquals(BuildConfig.ENABLE_GITHUB_UPDATE_CHECKS, EarlyAccess.visible.value)
        assertFalse(state.contains(activation))
        assertFalse(state.contains("last_day"))
        assertTrue(manager.activeNotifications.isEmpty())
        if (!BuildConfig.ENABLE_GITHUB_UPDATE_CHECKS) return
        check(31)
        assertEquals(start + 31 * day, state.getLong(activation, -1))
        assertEquals(1, manager.activeNotifications.size)
        manager.cancelAll()
        check(31)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun staleStatusCannotMoveExistingDeadlineOrRepeatReminder() {
        assumeTrue(BuildConfig.ENABLE_GITHUB_UPDATE_CHECKS)
        state.edit().putLong(activation, start).putLong("visible_until", start + day / 2)
            .putInt("last_day", 3).commit()
        EarlyAccess.refreshVisibility(app, start + 3 * day)
        assertTrue(EarlyAccess.visible.value)
        check(3)
        assertTrue(manager.activeNotifications.isEmpty())
        EarlyAccess.check(app, { start + 21 * day - 1 }) { null }
        assertTrue(EarlyAccess.visible.value)
        EarlyAccess.refreshVisibility(app, start + 21 * day)
        assertFalse(EarlyAccess.visible.value)
        check(22)
        assertEquals(1, calls)
    }

    @Test fun pendingAlwaysKeepsLinkButCannotSpendSlotsOrOverrideHide() {
        assumeTrue(BuildConfig.ENABLE_GITHUB_UPDATE_CHECKS)
        state.edit().clear().commit()
        EarlyAccess.refreshVisibility(app, start)
        assertTrue(EarlyAccess.visible.value)
        check(0, "pending")
        assertTrue(EarlyAccess.visible.value)
        EarlyAccess.refreshVisibility(app, start + day / 2)
        assertTrue(EarlyAccess.visible.value)
        assertFalse(state.contains(activation))
        assertFalse(state.contains("last_day"))
        assertTrue(manager.activeNotifications.isEmpty())
        check(1)
        manager.cancelAll()
        check(4, "pending")
        assertTrue(EarlyAccess.visible.value)
        assertEquals(0, state.getInt("last_day", -1))
        assertEquals(start + day, state.getLong(activation, -1))
        assertTrue(manager.activeNotifications.isEmpty())
        EarlyAccess.dismiss(app)
        EarlyAccess.refreshVisibility(app, start + 5 * day)
        assertFalse(EarlyAccess.visible.value)
        check(8)
        assertEquals(3, calls)
    }

    @Test fun clockRollbackKeepsLinkAndOriginalDeadlineWithoutAnExtraNotification() {
        assumeTrue(BuildConfig.ENABLE_GITHUB_UPDATE_CHECKS)
        state.edit().putLong(activation, start + 1).commit()
        EarlyAccess.refreshVisibility(app, start)
        assertTrue(EarlyAccess.visible.value)
        check(0)
        assertFalse(state.contains("last_day"))
        assertTrue(manager.activeNotifications.isEmpty())
        assertEquals(start + 1, state.getLong(activation, -1))
        EarlyAccess.refreshVisibility(app, start + 1 + 21 * day)
        assertFalse(EarlyAccess.visible.value)
    }

    @Test fun onlyDirectBuildsFetchEvenIfAnOldJobIsStillQueued() {
        check(0)
        assertEquals(if (BuildConfig.ENABLE_GITHUB_UPDATE_CHECKS) 1 else 0, calls)
        assertEquals(BuildConfig.ENABLE_GITHUB_UPDATE_CHECKS, EarlyAccess.visible.value)
        assertTrue(EarlyAccess.url.endsWith("?channel=${BuildConfig.RELEASE_CHANNEL}#google-play"))
        assertEquals("off", PlayStatus(1, "off", "active").forChannel("stable"))
        assertEquals("active", PlayStatus(1, "off", "active").forChannel("nightly"))
    }

    @Test @Config(sdk = [29])
    fun switchingToFdroidCancelsPendingWorkWithoutFetching() {
        val work = WorkManager.getInstance(app)
        val name = "play_early_access_2701"
        fun activeJobs() = work.getWorkInfosForUniqueWork(name).get(10, TimeUnit.SECONDS).count { !it.state.isFinished }
        fun queue() {
            val delayed = PeriodicWorkRequestBuilder<EarlyAccessWorker>(12, TimeUnit.HOURS)
                .setInitialDelay(1, TimeUnit.DAYS).build()
            work.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.KEEP, delayed)
                .result.get(10, TimeUnit.SECONDS)
            assertEquals(1, activeJobs())
        }
        queue()
        @Suppress("DEPRECATION")
        app.packageManager.setInstallerPackageName(app.packageName, "org.fdroid.fdroid")
        assertTrue(isInstalledFromFdroid(app))
        EarlyAccess.schedule(app)
        check(0)
        assertEquals(0, calls)
        assertFalse(EarlyAccess.visible.value)
        assertTrue(state.getBoolean("ended", false))
        assertEquals(0, activeJobs())
        queue()
        EarlyAccess.schedule(app)
        assertEquals(0, activeJobs())
        state.edit().clear().commit()
        queue()
        EarlyAccess.schedule(app)
        assertEquals(0, activeJobs())
        queue()
        check(0)
        assertEquals(0, activeJobs())
        assertEquals(0, calls)
    }

    @Test fun resumeAfterSleepExpiresOnlyTheNotificationUntilDay21() {
        assumeTrue(BuildConfig.ENABLE_GITHUB_UPDATE_CHECKS)
        check(0)
        EarlyAccess.refreshVisibility(app, start + day / 2 - 1)
        assertTrue(EarlyAccess.visible.value)
        EarlyAccess.refreshVisibility(app, start + day / 2)
        assertTrue(EarlyAccess.visible.value)
        assertEquals(0, manager.activeNotifications.size)
        check(20)
        EarlyAccess.refreshVisibility(app, start + 21 * day)
        assertFalse(EarlyAccess.visible.value)
        assertTrue(state.getBoolean("ended", false))
        check(21)
        assertEquals(2, calls)
    }

    @Test fun remindersOnlyOncePerSlotAndExpiryStopsChecks() {
        assumeTrue(BuildConfig.ENABLE_GITHUB_UPDATE_CHECKS)
        for (i in 0..20) {
            check(i)
            val expected = i in setOf(0, 3, 7)
            assertEquals("day $i", expected, manager.activeNotifications.isNotEmpty())
            manager.cancelAll()
            EarlyAccess.schedule(app)
            assertEquals(start, state.getLong(activation, -1))
            check(i)
            assertEquals(0, manager.activeNotifications.size)
        }
        check(21)
        check(22)
        assertEquals(42, calls)
        assertFalse(EarlyAccess.visible.value)
    }

    @Test fun pendingAcrossBuildsDoesNotConsumeAnySlotOrStartTheExpiryClock() {
        assumeTrue(BuildConfig.ENABLE_GITHUB_UPDATE_CHECKS)
        // Simulate the install timestamp left behind by the pre-activation build.
        check(0, "pending")
        check(25, "pending")
        EarlyAccess.check(app, { start + 26 * day }) { throw IOException() }
        val otherActive = if (BuildConfig.RELEASE_CHANNEL == "stable") {
            """{"version":1,"stable":"pending","nightly":"active"}"""
        } else {
            """{"version":1,"stable":"active","nightly":"pending"}"""
        }
        EarlyAccess.check(app, { start + 27 * day }) { otherActive }
        assertFalse(state.contains(activation))
        assertFalse(state.contains("last_day"))
        assertFalse(state.getBoolean("ended", false))
        assertTrue(EarlyAccess.visible.value)
        assertTrue(manager.activeNotifications.isEmpty())
        for (elapsed in 0..21) {
            check(30 + elapsed, if (elapsed == 2) "pending" else "active")
            assertEquals(start + 30 * day, state.getLong(activation, -1))
            assertEquals(elapsed in setOf(0, 3, 7), manager.activeNotifications.isNotEmpty())
            manager.cancelAll()
        }
        assertTrue(state.getBoolean("ended", false))
        assertFalse(EarlyAccess.visible.value)
    }

    @Test fun remoteStopBeforeFirstActivationIsPermanent() {
        assumeTrue(BuildConfig.ENABLE_GITHUB_UPDATE_CHECKS)
        state.edit().clear().commit()
        check(0, "pending")
        check(24, "off")
        check(25)
        assertEquals(2, calls)
        assertFalse(state.contains(activation))
        assertTrue(state.getBoolean("ended", false))
        assertFalse(EarlyAccess.visible.value)
    }

    @Test fun missingPermissionOfflineInvalidAndLateChecksDoNotCatchUp() {
        assumeTrue(BuildConfig.ENABLE_GITHUB_UPDATE_CHECKS)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        check(0)
        assertTrue(EarlyAccess.visible.value)
        assertEquals(0, manager.activeNotifications.size)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        check(0)
        EarlyAccess.check(app, { start + 3 * day }) { throw IOException() }
        assertTrue(EarlyAccess.visible.value)
        for (invalid in listOf(null, "bogus", "{}", """{"version":2,"stable":"active","nightly":"active"}""")) {
            EarlyAccess.check(app, { start + 3 * day }) { invalid }
            assertTrue(EarlyAccess.visible.value)
        }
        check(4)
        check(7, "pending")
        check(8)
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test fun remoteStopRemovesExistingNoticeAndSurvivesNewBuild() {
        assumeTrue(BuildConfig.ENABLE_GITHUB_UPDATE_CHECKS)
        check(0)
        assertTrue(EarlyAccess.visible.value)
        check(1, "off")
        EarlyAccess.schedule(app)
        check(3)
        assertEquals(2, calls)
        assertFalse(EarlyAccess.visible.value)
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test fun dismissWhileRequestRunsCannotResurrectTheNotice() {
        assumeTrue(BuildConfig.ENABLE_GITHUB_UPDATE_CHECKS)
        EarlyAccess.check(app, { start }) {
            EarlyAccess.dismiss(app)
            """{"version":1,"stable":"active","nightly":"active"}"""
        }
        check(3)
        assertEquals(0, calls)
        assertFalse(EarlyAccess.visible.value)
        assertEquals(0, manager.activeNotifications.size)
    }
}
