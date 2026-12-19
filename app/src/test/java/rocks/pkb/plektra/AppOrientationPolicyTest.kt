package rocks.pkb.plektra

import android.app.Activity
import android.content.pm.ActivityInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AppOrientationPolicyTest {

    @After
    fun tearDown() {
        AppOrientationPolicy.resetForTests()
    }

    @Test
    fun locksOpaqueFullscreenActivityToPortraitOnTargetHardware() {
        AppOrientationPolicy.portraitLockDetector = { true }
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

        AppOrientationPolicy.applyIfNeeded(activity)

        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, activity.requestedOrientation)
    }

    @Test
    fun leavesOrientationUnchangedOnOtherHardware() {
        AppOrientationPolicy.portraitLockDetector = { false }
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

        AppOrientationPolicy.applyIfNeeded(activity)

        assertNotEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, activity.requestedOrientation)
    }

    @Test
    fun skipsTranslucentActivities() {
        AppOrientationPolicy.portraitLockDetector = { true }
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        activity.setTheme(android.R.style.Theme_Translucent_NoTitleBar)
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

        AppOrientationPolicy.applyIfNeeded(activity)

        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, activity.requestedOrientation)
    }

    @Test
    fun skipsFloatingActivities() {
        AppOrientationPolicy.portraitLockDetector = { true }
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        activity.setTheme(android.R.style.Theme_Dialog)
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

        AppOrientationPolicy.applyIfNeeded(activity)

        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, activity.requestedOrientation)
    }
}
