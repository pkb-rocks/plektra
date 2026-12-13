package rocks.pkb.plektra.dictionaries

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import rocks.pkb.plektra.SettingLinkIds
import java.io.File
import java.util.Locale

class LanguagePackTest {
    @get:Rule val folder = TemporaryFolder()

    private fun model(lang: String, version: Int = 3) = ModelItem(
        id = "${lang}_en", filename = "plektra_lm_${lang}_en.zip",
        url = "https://github.com/pkb-rocks/plektra-dict/releases/download/v$version/plektra_lm_${lang}_en.zip",
        bytes = 300L, sha256 = "a".repeat(64), name = lang, languages = listOf(lang, "en")
    )

    @Test
    fun catalogRejectsPreviewsRollbacksAndConflictingHashes() {
        val shipped = listOf(model("de"), model("fr"))
        assertNull(freshModelCatalog(emptyList(), listOf(model("fr", 2))))
        assertNull(freshModelCatalog(shipped, emptyList()))
        assertNull(freshModelCatalog(shipped, null))
        assertNull(freshModelCatalog(shipped, listOf(model("fr").copy(sha256 = "b".repeat(64)))))
        val next = listOf(model("fr", 4).copy(sha256 = "b".repeat(64)))
        assertEquals(next, freshModelCatalog(shipped, next))
        assertNull(freshModelCatalog(next, shipped))
        assertEquals(shipped, freshModelCatalog(shipped, shipped))
    }

    private val french = DictionaryItem("fr_base", "fr_base.dict", "", 100L, "", "", "Français", "", "fr")

    @Test
    fun onlyPacksMatchingTheActiveWritingLanguagesOfferActivation() {
        val pair = model("fr")
        val single = pair.copy(id = "fr", languages = listOf("fr"))
        fun matches(vararg active: String) = languagePacks(
            emptyList(), listOf(pair, single), emptyList(), emptySet(), active.toList()
        ).filter { it.matchesStyle }.map { it.id }

        assertEquals(listOf("fr"), matches("fr"))
        assertEquals(listOf("fr_en", "fr"), matches("en", "fr"))
        assertTrue(matches("de").isEmpty())
    }

    @Test
    fun packOnlyRequestsMissingDictionaryAndUsesSystemLanguages() {
        val catalog = listOf(model("de"), model("it"), model("fr"))
        fun packs(files: Set<String>) = languagePacks(emptyList(), catalog, listOf(french), files, listOf("fr", "it"))
        val before = packs(emptySet())
        assertEquals(listOf("fr_en", "it_en", "de_en"), before.map { it.id })
        assertEquals(400L, before.first().downloadBytes)
        assertEquals("Français + Anglais", before.first().displayName(Locale.FRENCH))
        val after = packs(setOf(french.filename)).first()
        assertNull(after.dictionary)
        assertEquals(300L, after.downloadBytes)
    }

    @Test
    fun updatesComeFirstButSameOrOlderVersionsCannotReplaceInstalledWeights() {
        val installed = InstalledModel("fr_en", folder.root, listOf("fr", "en"), 300L,
            sha256 = "b".repeat(64), releaseNumber = 3)
        fun first(v: Int) = languagePacks(listOf(installed), listOf(model("de"), model("fr", v)),
            listOf(french), emptySet(), listOf("de")).first()
        assertEquals("fr_en", first(4).id)
        assertTrue(first(4).hasUpdate)
        assertEquals("de_en", first(3).id)
        assertEquals("de_en", first(2).id)
        val same = LanguagePack("fr_en", installed, model("fr", 4).copy(sha256 = installed.sha256!!), french)
        assertFalse(same.hasUpdate)
        assertEquals(100L, same.downloadBytes)
    }

    @Test
    fun packCannotReplaceADictionaryImportedDuringDownload() {
        val target = File(folder.root, french.filename)
        val staged = folder.newFile("staged").apply { writeText("catalog") }
        target.writeText("my own import")
        assertFalse(DictionaryRepositoryManager.publishDictionary(staged, target))
        assertEquals("my own import", target.readText())
        val missing = File(folder.root, "it_base.dict")
        assertTrue(DictionaryRepositoryManager.publishDictionary(staged, missing))
        assertFalse("The staged file must be renamed, not linked", staged.exists())
        assertEquals("catalog", missing.readText())
        assertEquals("my own import", target.readText())
    }

    @Test
    fun directAndCombinedDownloadsNeverReplaceAnImportInEitherPublicationOrder() {
        for (manualFirst in listOf(false, true)) {
            val dir = folder.newFolder()
            val target = File(dir, french.filename)
            val remote = File(dir, "download.tmp").apply { writeText("catalog") }
            val local = File(dir, "import.tmp").apply { writeText("personal") }
            fun publishImport() = DictionaryFileInstaller.publish(local, target, replace = true)
            if (manualFirst) assertTrue(publishImport())
            assertEquals(!manualFirst, DictionaryRepositoryManager.publishDictionary(remote, target))
            if (!manualFirst) assertTrue(publishImport())
            assertEquals("personal", target.readText())
            assertFalse(local.exists())
            assertEquals(manualFirst, remote.exists())
        }
    }

    @Test
    fun disabledPredictionsLinkToTheRelevantSettingWithoutChangingPreferences() {
        assertEquals(SettingLinkIds.AUTO_CORRECTION_EXPERIMENTAL_SUGGESTIONS, missingSuggestionSetting(false, false))
        assertEquals(SettingLinkIds.AUTO_CORRECTION_SUGGESTIONS, missingSuggestionSetting(true, false))
        assertNull(missingSuggestionSetting(true, true))
    }
}
