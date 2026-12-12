package rocks.pkb.plektra.dictionaries

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import rocks.pkb.plektra.KeyboardBarConfiguration
import rocks.pkb.plektra.SettingLinkIds
import rocks.pkb.plektra.SettingsManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LanguagePackProfileTest {
    @Test
    fun downloadAndUseFollowsTheActiveBarOnEveryResume() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        SettingsManager.setExperimentalSuggestionsEnabled(app, true)
        val viewModel = LanguagePacksViewModel(app)
        for (normal in listOf(true, false)) {
            SettingsManager.setSuggestionsEnabled(app, normal)
            val slim = KeyboardBarConfiguration.read(app).slimProfile.copy(suggestions = !normal)
            KeyboardBarConfiguration.setSlimProfile(app, slim)
            for (active in listOf(true, false)) {
                SettingsManager.setSlimModeActive(app, active)
                viewModel.onResume()
                val expected = if (normal != active) null else SettingLinkIds.AUTO_CORRECTION_SUGGESTIONS
                assertEquals("normal=$normal, slimActive=$active", expected, viewModel.state.value.missingSetting)
            }
        }
        SettingsManager.setExperimentalSuggestionsEnabled(app, false)
        viewModel.onResume()
        assertEquals(SettingLinkIds.AUTO_CORRECTION_EXPERIMENTAL_SUGGESTIONS, viewModel.state.value.missingSetting)
    }
}
