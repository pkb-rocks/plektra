package rocks.pkb.plektra.update

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import rocks.pkb.plektra.BuildConfig
import rocks.pkb.plektra.R
import rocks.pkb.plektra.TutorialActivity

@RunWith(AndroidJUnit4::class)
class EarlyAccessTutorialDeviceTest {
    @Test fun updatePageKeepsLinkBeforeAndAfterActivationEvenWhenPending() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        assumeTrue(shouldUseGithubUpdateChecks(app))
        val device = UiDevice.getInstance(instrumentation)
        val name = "test_campaign_" + UUID.randomUUID()
        val testCampaign = object : ContextWrapper(app) {
            override fun getSharedPreferences(key: String, mode: Int) =
                super.getSharedPreferences(if (key == "play_early_access_2701") name else key, mode)
        }
        // Keep notification scheduling and the real installation's activation date untouched.
        app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().putInt("last_day", 0).apply()
        val intent = Intent(app, TutorialActivity::class.java)
            .putExtra(TutorialActivity.EXTRA_UPDATE_TUTORIAL, true)
            .putExtra(TutorialActivity.EXTRA_PREVIEW_UPDATE_TUTORIAL, true)
            .putExtra(TutorialActivity.EXTRA_PREVIOUS_VERSION, "26.12")
        val nightly = BuildConfig.RELEASE_CHANNEL == "nightly"
        try {
            ActivityScenario.launch<TutorialActivity>(intent).use { scenario ->
                var title = ""
                scenario.onActivity {
                    title = it.getString(if (nightly) R.string.early_access_title_nightly else R.string.early_access_title_stable)
                }
                instrumentation.waitForIdleSync()
                fun change(status: String) {
                    EarlyAccess.check(testCampaign) {
                        """{"version":1,"stable":"$status","nightly":"$status"}"""
                    }
                }
                EarlyAccess.refreshVisibility(testCampaign)
                assertTrue(device.wait(Until.hasObject(By.textContains(title)), 10_000))
                change("pending")
                instrumentation.waitForIdleSync()
                assertTrue(device.hasObject(By.textContains(title)))
                assertFalse(app.getSharedPreferences(name, Context.MODE_PRIVATE)
                    .contains("active_since_" + BuildConfig.RELEASE_CHANNEL))
                change("active")
                assertTrue(device.wait(Until.hasObject(By.textContains(title)), 10_000))
                change("pending")
                instrumentation.waitForIdleSync()
                assertTrue(device.hasObject(By.textContains(title)))
            }
        } finally {
            EarlyAccess.refreshVisibility(app)
            app.deleteSharedPreferences(name)
        }
    }
}
