package rocks.pkb.plektra.dictionaries

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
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
    fun directDownloadKeepsProgressAndOnlyStartsOnceAcrossActivityRecreation() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        fun packs() = ViewModelProvider(activity.get())[LanguagePacksViewModel::class.java]
        val item = DictionaryItem("fr_base", "fr_base.dict", "", 400000L, "", "", "Français", "", "fr")
        val response = CompletableDeferred<DownloadResult>()
        val looper = shadowOf(android.os.Looper.getMainLooper())
        var requests = 0
        fun start() = packs().downloadDictionary(item) { _, _, progress ->
            requests++
            progress?.invoke(200000L, item.bytes)
            response.await()
        }
        start()
        looper.idle()
        activity.recreate()
        start()
        looper.idle()
        assertEquals(1, requests)
        assertEquals(200000L to item.bytes, packs().state.value.dictionaryProgress[item.id])
        packs().install(LanguagePack("fr_en", null, null, item))
        assertEquals(null, packs().state.value.transfer)
        response.complete(DownloadResult.Success(item.filename))
        looper.idle()
        val finished = packs().state.value
        assertEquals(emptySet<String>(), finished.dictionaryProgress.keys)
        assertEquals(1, finished.dictionaryRevision)
        assertEquals(DownloadResult.Success(item.filename), finished.dictionaryNotices.single().result)
        packs().dismissDictionaryNotice()
        assertEquals(0, packs().state.value.dictionaryNotices.size)
        activity.pause().stop().destroy()
    }

    @Test
    fun consecutiveOfflineAttemptsHaveDistinctNoticeKeysAndDoNotHideSuccess() {
        val packs = LanguagePacksViewModel(ApplicationProvider.getApplicationContext())
        val item = DictionaryItem("fr_base", "fr_base.dict", "", 100L, "", "", "Français", "", "fr")
        fun complete(result: DownloadResult) {
            packs.downloadDictionary(item) { _, _, _ -> result }
            shadowOf(android.os.Looper.getMainLooper()).idle()
        }
        complete(DownloadResult.NetworkError)
        val first = packs.state.value.dictionaryNotices.single()
        complete(DownloadResult.NetworkError)
        complete(DownloadResult.Success(item.filename))
        packs.dismissDictionaryNotice()
        val second = packs.state.value.dictionaryNotices.first()
        assertEquals(first.result, second.result)
        org.junit.Assert.assertNotEquals(first, second)
        packs.dismissDictionaryNotice()
        assertEquals(DownloadResult.Success(item.filename), packs.state.value.dictionaryNotices.single().result)
    }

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
