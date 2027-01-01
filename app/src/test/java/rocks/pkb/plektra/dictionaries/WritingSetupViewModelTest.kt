package rocks.pkb.plektra.dictionaries

import android.inputmethodservice.InputMethodService
import android.os.Looper
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rocks.pkb.plektra.KeyboardBarConfiguration
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.WritingSetupSelection
import rocks.pkb.plektra.WritingStyle
import rocks.pkb.plektra.inputmethod.ImeSubtypeRegistry
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-rUS")
class WritingSetupViewModelTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val models get() = ModelRepositoryManager.offlineCatalog(app).items
    private val dictionaries get() = DictionaryRepositoryManager.offlineCatalog(app).items

    @Before fun clear() {
        SettingsManager.getPreferences(app).edit().clear().commit()
    }

    private fun await(condition: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + 5_000_000_000L
        while (true) {
            main.idle()
            if (condition()) return
            check(System.nanoTime() < deadline) { "Timed out waiting for writing setup" }
            Thread.sleep(5)
        }
    }

    private fun installed(id: String) {
        val dir = File(ModelRepositoryManager.modelsRootDir(app), id).apply { mkdirs() }
        File(dir, "test.onnx").writeText("fixture")
        File(dir, "tokenizer.json").writeText("{}")
    }

    @Test fun recommendationsUseSelectedLanguagesAndOnlyCountMissingFiles() {
        val bundled = app.assets.list("common/dictionaries_serialized")!!.toSet()
        fun pack(vararg languages: String) =
            recommendedPack(emptyList(), models, dictionaries, bundled, languages.toList())
        assertEquals("de", pack("de")!!.id)
        assertEquals("de_en", pack("en", "de")!!.id)
        assertEquals(models.single { it.id == "de_en" }.bytes, pack("de", "en")!!.downloadBytes)
        assertEquals("fr", pack("fr", "it")!!.id)
        assertEquals("fr_en", pack("en", "fr", "de")!!.id)
        assertNull(pack("uk"))
        val pair = models.single { it.id == "fr_en" }
        val dictionary = dictionaries.single { it.id == "fr_base" }
        assertEquals(pair.bytes + dictionary.bytes, pack("en", "fr")!!.downloadBytes)
        val local = InstalledModel(pair.id, app.filesDir, pair.languages, 300, sha256 = "old", releaseNumber = 1)
        fun existing(files: Set<String>) = recommendedPack(listOf(local), models, dictionaries, files, pair.languages)!!
        assertEquals(dictionary.bytes, existing(bundled).downloadBytes)
        assertEquals(0L, existing(bundled + dictionary.filename).downloadBytes)
    }

    @Test fun untouchedSystemSuggestionBindsOnceEvenWhenTheFirstSubtypeUsesAnotherLayout() {
        val setup = WritingSetupViewModel(app)
        await { !setup.state.value.loading }
        assertEquals(listOf("en"), setup.state.value.selected)
        val first = WritingStyle("de_DE", "qwertz")
        WritingSetupSelection.bindFirstSubtype(app, first)
        assertEquals(listOf("en"), first.languages(app))
        assertEquals(null, setup.state.value.transfer)
        assertEquals("qwerty", SettingsManager.getKeyboardLayout(app))
    }

    @Test fun changingAppLanguageAndBindingTheFirstRealSubtypeKeepTheOrderedSelection() {
        val setup = WritingSetupViewModel(app)
        await { !setup.state.value.loading }
        assertEquals(listOf("en"), setup.state.value.selected)
        setup.toggle("en")
        assertEquals(listOf("en"), setup.state.value.selected)
        setup.toggle("de")
        SettingsManager.setAppLanguageTag(app, "it")
        val reopened = WritingSetupViewModel(app)
        await { !reopened.state.value.loading }
        assertEquals(listOf("en", "de"), reopened.state.value.selected)
        assertEquals(listOf("de", "en"), reopened.state.value.modelLanguages)
        val first = WritingStyle("de_DE", "qwertz")
        val second = WritingStyle("fr_FR", "azerty")
        val ime = ImeSubtypeRegistry(app, InputMethodService::class.java)
        val subtype = InputMethodSubtype.InputMethodSubtypeBuilder().setSubtypeLocale("de_DE")
            .setSubtypeMode("keyboard").setSubtypeExtraValue("KeyboardLayoutSet=qwertz").build()
        shadowOf(app.getSystemService(InputMethodManager::class.java)).setCurrentInputMethodSubtype(subtype)
        assertEquals("en", ime.getLocaleFromSubtype().language)
        assertEquals(listOf("de"), ime.getAdditionalSuggestionLocalesForActiveInputStyle().map { it.language })
        WritingSetupSelection.bindFirstSubtype(app, second)
        assertEquals(listOf("en", "de"), first.languages(app))
        assertEquals(listOf("fr"), second.languages(app))
        assertEquals("it", SettingsManager.getAppLanguageTag(app))
    }

    @Test fun existingSelectionsRemainIntactOnFirstSubtypeAndOnOpeningSetup() {
        val current = WritingStyle.current(app)
        current.select(app, listOf("fr", "de-AT"))
        val setup = WritingSetupViewModel(app)
        await { !setup.state.value.loading }
        assertEquals(listOf("fr", "de"), setup.state.value.selected)
        setup.useDictionaries()
        assertEquals(listOf("fr", "de"), current.languages(app))
        assertEquals(listOf("de-AT"),
            SettingsManager.getAdditionalSuggestionLocalesForInputStyle(app, current.locale, current.layout))
        clear()
        WritingSetupSelection.select(app, listOf("it"))
        val actual = WritingStyle("de_DE", "qwertz")
        actual.select(app, listOf("de", "fr"))
        WritingSetupSelection.bindFirstSubtype(app, actual)
        assertEquals(listOf("de", "fr"), actual.languages(app))
    }

    private fun configureBars(slim: Boolean) {
        SettingsManager.setSlimModeActive(app, slim)
        SettingsManager.setSuggestionsEnabled(app, false)
        SettingsManager.setStatusBarVariationsEnabled(app, true)
        KeyboardBarConfiguration.setArrangement(app, rocks.pkb.plektra.KeyboardBarArrangement.SUGGESTIONS_FIRST)
        KeyboardBarConfiguration.setSlimProfile(app,
            rocks.pkb.plektra.KeyboardBarProfile(false, true, false, true, false))
        SettingsManager.setStatusBarSlotsLeft(app, listOf("clipboard", "emoji"))
        SettingsManager.setStatusBarSlotsRight(app, listOf("undo", "redo"))
        SettingsManager.setSlimStatusBarSlotsLeft(app, listOf("settings"))
        SettingsManager.setSlimStatusBarSlotsRight(app, listOf("symbols"))
    }

    private fun bars() = listOf(
        SettingsManager.getSlimModeActive(app), KeyboardBarConfiguration.read(app),
        KeyboardBarConfiguration.read(app, software = true),
        SettingsManager.getStatusBarSlotsLeft(app), SettingsManager.getStatusBarSlotsRight(app),
        SettingsManager.getSlimStatusBarSlotsLeft(app), SettingsManager.getSlimStatusBarSlotsRight(app)
    )

    @Test fun languageChangeAndLocalDictionariesPreserveBothBarsAndExplicitCorrectionOptOut() {
        configureBars(slim = false)
        SettingsManager.setAutoReplaceOnSpaceEnter(app, false)
        val before = bars()
        val store = LanguagePackStore(app,
            fetchDictionary = { _, _, _ -> error("local only") },
            fetchModel = { _, _, _ -> error("no model requested") })
        val setup = WritingSetupViewModel(app, store)
        await { !setup.state.value.loading }
        setup.toggle("de")
        assertEquals(before, bars())
        setup.useDictionaries()
        assertEquals(before, bars())
        assertFalse(SettingsManager.isAutoReplaceOnSpaceEnterActive(app))
        val reopened = WritingSetupViewModel(app, store)
        await { !reopened.state.value.loading }
        assertTrue(reopened.state.value.dictionariesOnly)
        assertEquals(listOf("en", "de"), reopened.state.value.selected)
        assertEquals(before, bars())
    }

    @Test fun hiddenSuggestionsDoNotDeactivateInstalledModelOrRequireAnotherDownload() {
        configureBars(slim = false)
        installed("en")
        SettingsManager.setNeuralLmRerankEnabled(app, true)
        val setup = WritingSetupViewModel(app)
        await { !setup.state.value.loading }
        assertTrue(setup.state.value.active)
        assertEquals(0L, setup.state.value.downloadBytes)
    }

    @Test fun successfulDownloadKeepsHiddenBarsAndDictionaryCorrections() {
        configureBars(slim = false)
        SettingsManager.setNeuralLmRerankEnabled(app, false)
        SettingsManager.setAutoReplaceOnSpaceEnter(app, true)
        val before = bars()
        var requests = 0
        val store = LanguagePackStore(app, fetchModel = { _, item, _ ->
            requests++
            installed(item.id)
            ModelDownloadResult.Success(item.id)
        })
        val setup = WritingSetupViewModel(app, store)
        await { !setup.state.value.loading }
        setup.install()
        await { setup.state.value.active }
        assertEquals(before, bars())
        assertTrue(SettingsManager.isAutoReplaceOnSpaceEnterActive(app))
        assertTrue(rocks.pkb.plektra.core.suggestions.dictionariesNeeded(app, { false }, java.util.Locale.ENGLISH, emptyList()))
        val reopened = WritingSetupViewModel(app, store)
        await { !reopened.state.value.loading }
        assertTrue(reopened.state.value.active)
        reopened.install()
        assertEquals(1, requests)
    }

    @Test fun localActivationAndDictionaryFallbackChangeOnlyRequiredSettings() {
        installed("en")
        SettingsManager.setExperimentalSuggestionsEnabled(app, false)
        configureBars(slim = true)
        val before = bars()
        SettingsManager.setNeuralLmRerankEnabled(app, false)
        val setup = WritingSetupViewModel(app, LanguagePackStore(app,
            fetchDictionary = { _, _, _ -> error("already bundled") },
            fetchModel = { _, _, _ -> error("already installed") }))
        await { !setup.state.value.loading }
        assertFalse(setup.state.value.active)
        assertEquals(0L, setup.state.value.downloadBytes)
        setup.install()
        assertTrue(setup.state.value.active)
        assertTrue(SettingsManager.isExperimentalSuggestionsEnabled(app))
        assertEquals(before, bars())
        assertFalse(SettingsManager.getSuggestionsEnabled(app))
        setup.useDictionaries()
        assertTrue(setup.state.value.dictionariesOnly)
        assertFalse(SettingsManager.getNeuralLmRerankEnabled(app))
        assertEquals(before, bars())
        assertEquals("en", ModelRepositoryManager.listInstalledModels(app).single().id)
    }

    @Test fun failureKeepsTheCompletedDictionaryAndRetryResumesWithoutDuplicateWork() {
        SettingsManager.setNeuralLmRerankEnabled(app, false)
        var dictRequests = 0
        var modelRequests = 0
        val offline = CompletableDeferred<ModelDownloadResult>()
        val store = LanguagePackStore(app,
            fetchDictionary = { _, item, progress ->
                dictRequests++
                val dir = File(app.filesDir, "dictionaries_serialized/custom").apply { mkdirs() }
                File(dir, item.filename).writeText("fixture")
                progress?.invoke(item.bytes, item.bytes)
                DownloadResult.Success(item.filename)
            },
            fetchModel = { _, item, progress ->
                modelRequests++
                progress?.invoke(200_000L, item.bytes)
                if (modelRequests == 1) offline.await() else {
                    installed(item.id)
                    ModelDownloadResult.Success(item.id)
                }
            })
        val setup = WritingSetupViewModel(app, store)
        await { !setup.state.value.loading }
        setup.toggle("fr")
        val total = setup.state.value.downloadBytes
        assertEquals(0, modelRequests)
        setup.install()
        setup.install()
        setup.toggle("de")
        val reopened = WritingSetupViewModel(app, store)
        await { reopened.state.value.transfer != null && !reopened.state.value.loading }
        reopened.onResume()
        reopened.install()
        val progress = reopened.state.value.transfer!!
        assertEquals(total, progress.total)
        assertEquals(dictionaries.single { it.id == "fr_base" }.bytes + 200_000L, progress.done)
        assertEquals(listOf("en", "fr"), reopened.state.value.selected)
        assertEquals(1, modelRequests)
        offline.complete(ModelDownloadResult.NetworkError)
        await { reopened.state.value.error == WritingSetupError.NETWORK }
        assertFalse(SettingsManager.getNeuralLmRerankEnabled(app))
        assertEquals(models.single { it.id == "fr_en" }.bytes, reopened.state.value.downloadBytes)
        reopened.install()
        await { reopened.state.value.active }
        assertEquals(1, dictRequests)
        assertEquals(2, modelRequests)
        assertNull(reopened.state.value.error)
    }

    @Test fun anEmptyDictionaryIsNeitherOverwrittenNorTreatedAsInstalled() {
        SettingsManager.setNeuralLmRerankEnabled(app, false)
        val file = File(app.filesDir, "dictionaries_serialized/custom/fr_base.dict")
        file.parentFile!!.mkdirs()
        assertTrue(file.createNewFile())
        installed("fr_en")
        val setup = WritingSetupViewModel(app, LanguagePackStore(app,
            fetchModel = { _, _, _ -> error("must resolve the dictionary first") }))
        await { !setup.state.value.loading }
        setup.toggle("fr")
        assertEquals(dictionaries.single { it.id == "fr_base" }.bytes, setup.state.value.downloadBytes)
        setup.install()
        await { setup.state.value.error == WritingSetupError.INTEGRITY }
        assertFalse(setup.state.value.active)
        assertFalse(SettingsManager.getNeuralLmRerankEnabled(app))
        assertTrue(file.isFile)
        assertEquals(0L, file.length())
    }

    @Test fun failedPrerequisiteDoesNotFetchTheModelOrEnableDisabledSuggestions() {
        SettingsManager.setExperimentalSuggestionsEnabled(app, false)
        val store = LanguagePackStore(app,
            fetchDictionary = { _, _, _ -> DownloadResult.CopyError },
            fetchModel = { _, _, _ -> error("missing required dictionary") })
        val setup = WritingSetupViewModel(app, store)
        await { !setup.state.value.loading }
        setup.toggle("fr")
        setup.install()
        await { setup.state.value.error == WritingSetupError.STORAGE }
        assertFalse(SettingsManager.isExperimentalSuggestionsEnabled(app))
        assertEquals(listOf("en"), setup.state.value.localDictionaryLanguages)
        setup.toggle("fr")
        assertNull(setup.state.value.error)
    }

    @Test fun managementAndSetupObserveTheSameDictionaryTransfer() {
        val setup = WritingSetupViewModel(app)
        val management = LanguagePacksViewModel(app)
        await { !setup.state.value.loading }
        val response = CompletableDeferred<DownloadResult>()
        val item = dictionaries.single { it.id == "fr_base" }
        management.downloadDictionary(item) { _, _, _ -> response.await() }
        await { setup.state.value.loading }
        setup.install()
        assertNull(management.state.value.transfer)
        assertTrue(item.id in management.state.value.dictionaryProgress)
        response.complete(DownloadResult.NetworkError)
        await { !setup.state.value.loading }
        assertNull(setup.state.value.error)
        assertEquals(listOf("en"), setup.state.value.selected)
    }

    @Test fun cancelledDownloadAndIntegrityFailuresDoNotActivateTheModel() {
        SettingsManager.setNeuralLmRerankEnabled(app, false)
        val waiting = CompletableDeferred<ModelDownloadResult>()
        var attempts = 0
        val store = LanguagePackStore(app, fetchModel = { _, _, _ ->
            if (++attempts == 1) waiting.await() else ModelDownloadResult.HashMismatch
        })
        val setup = WritingSetupViewModel(app, store)
        await { !setup.state.value.loading }
        setup.install()
        await { setup.state.value.transfer != null }
        setup.cancel()
        await { !setup.state.value.loading && setup.state.value.transfer == null }
        assertNull(setup.state.value.error)
        setup.install()
        await { setup.state.value.error == WritingSetupError.INTEGRITY }
        assertFalse(SettingsManager.getNeuralLmRerankEnabled(app))
        setup.useDictionaries()
        assertNull(setup.state.value.error)
    }
}
