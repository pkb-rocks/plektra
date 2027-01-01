package rocks.pkb.plektra.backup

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.core.suggestions.AutoReplaceExceptions
import rocks.pkb.plektra.core.suggestions.UnknownWordLearningStorage
import rocks.pkb.plektra.core.suggestions.UnknownWordStore
import rocks.pkb.plektra.core.suggestions.UserDictionaryStore

/**
 * Counts of unknown words that are not learned yet are a record of typing: no Plektra backup,
 * Android backup or device transfer may take them along. Learned words and removal blocks are
 * dictionary content and travel with the backup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class UnknownWordBackupExclusionTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var store: UnknownWordStore

    @Before
    fun setUp() {
        SettingsManager.getPreferences(context).edit().clear().commit()
        store = UnknownWordStore(context).apply { clearUnknownWordCounts() }
    }

    @After
    fun tearDown() {
        store.clearUnknownWordCounts()
        store.close()
        UserDictionaryStore().removeWord(context, LEARNED)
        UnknownWordLearningStorage.flushForTests()
        SettingsManager.getPreferences(context).edit().clear().commit()
    }

    @Test
    fun plektraBackupCarriesLearnedWordsAndBlocksButNoCounts() = runBlocking {
        store.recordUnknownWord("de-DE", COUNTED, COUNTED, false, 1L)
        UserDictionaryStore().addWord(context, LEARNED, autoLearned = true)
        store.blockUnknownWord(REMOVED, 2L)

        val archive = File.createTempFile("unknown_words_", ".zip", context.cacheDir)
        try {
            assertTrue(BackupManager.createBackup(context, Uri.fromFile(archive)) is BackupResult.Success)
            val entries = readEntries(archive)

            assertTrue(entries.keys.toString(), entries.keys.none { it.contains("unknown_word") || it.endsWith(".db") })
            assertTrue("no backup entry names the counted word", entries.values.none { it.contains(COUNTED) })
            val prefs = entries.getValue("prefs/plektra_prefs.json")
            assertTrue(prefs.contains(LEARNED))
            assertTrue(prefs.contains(UnknownWordStore.KEY_BLOCKED_WORDS))
            assertTrue(prefs.contains(REMOVED))
        } finally {
            archive.delete()
        }
    }

    @Test
    fun blocksAreRestoredWithTheDictionary() = runBlocking {
        store.blockUnknownWord(REMOVED, 1L)
        val archive = File.createTempFile("unknown_word_blocks_", ".zip", context.cacheDir)
        try {
            assertTrue(BackupManager.createBackup(context, Uri.fromFile(archive)) is BackupResult.Success)
            SettingsManager.getPreferences(context).edit().clear().commit()
            assertFalse(store.isUnknownWordBlocked(REMOVED))

            val restored = RestoreManager.restore(
                context = context,
                sourceUri = Uri.fromFile(archive),
                importMode = RestoreManager.ImportMode.UNCHANGED
            )
            assertTrue(restored is RestoreResult.Success)
            assertTrue(store.isUnknownWordBlocked(REMOVED))
        } finally {
            archive.delete()
        }
    }

    @Test
    fun restoringSettingsWithLearningOffDeletesTheCounts() = runBlocking {
        // Written without the setter, as a restore writes preferences.
        SettingsManager.getPreferences(context).edit()
            .putInt(SettingsManager.KEY_SUGGESTIONS_AUTO_LEARN_THRESHOLD, 0)
            .commit()
        val archive = File.createTempFile("unknown_words_off_", ".zip", context.cacheDir)
        try {
            assertTrue(BackupManager.createBackup(context, Uri.fromFile(archive)) is BackupResult.Success)
            store.recordUnknownWord("de-DE", COUNTED, COUNTED, false, 1L)

            assertTrue(
                RestoreManager.restore(context, Uri.fromFile(archive), RestoreManager.ImportMode.UNCHANGED)
                    is RestoreResult.Success
            )
            UnknownWordLearningStorage.flushForTests()

            assertEquals(null, store.unknownWordCount("de-DE", COUNTED))
        } finally {
            archive.delete()
        }
    }

    @Test
    fun backupContractKnowsTheBlocksAndNoCounts() {
        assertEquals(
            PreferenceValueType.STRING,
            PreferenceSchemas.expectedType("plektra_prefs", UnknownWordStore.KEY_BLOCKED_WORDS)
        )
        assertEquals(
            PreferenceValueType.STRING,
            PreferenceSchemas.expectedType("plektra_prefs", "user_dictionary_entries")
        )
    }

    @Test
    fun correctionExceptionsAreExcludedFromEveryBackupAndDeviceTransfer() = runBlocking {
        val file = AutoReplaceExceptions.FILE
        val path = "sharedpref" to "$file.xml"
        assertTrue(path in rules(R.xml.backup_rules, "full-backup-content", "exclude"))
        assertTrue(path in rules(R.xml.data_extraction_rules, "cloud-backup", "exclude"))
        assertTrue(path in rules(R.xml.data_extraction_rules, "device-transfer", "exclude"))
        val archive = File.createTempFile("correction_exceptions_", ".zip", context.cacheDir)
        try {
            val exceptions = AutoReplaceExceptions { context }
            repeat(2) {
                exceptions.reject("teh", "the", true)
                exceptions.finishSession()
            }
            assertTrue(exceptions.blocks("teh", "the", true))
            assertTrue(BackupManager.createBackup(context, Uri.fromFile(archive)) is BackupResult.Success)
            val entries = readEntries(archive)
            assertTrue(entries.keys.none { it.contains(file) })
            val keys = context.getSharedPreferences(file, Context.MODE_PRIVATE).all.keys.filter { it.length > 10 }
            assertTrue(keys.isNotEmpty())
            assertTrue(entries.values.none { content -> keys.any { content.contains(it) } })
        } finally {
            SettingsManager.resetAutoReplaceExceptions(context)
            archive.delete()
        }
    }

    @Test
    fun androidBackupAndDeviceTransferLeaveTheCountDatabaseAndItsJournalsBehind() {
        val countFiles = listOf("", "-journal", "-wal", "-shm").map { UnknownWordStore.DATABASE_NAME + it }

        // Cloud and legacy full backups only take what they include: no database at all.
        assertTrue(rules(R.xml.backup_rules, "full-backup-content", "include").none { it.first == "database" })
        assertTrue(rules(R.xml.data_extraction_rules, "cloud-backup", "include").none { it.first == "database" })
        // Device transfer takes everything it does not exclude.
        assertTrue(rules(R.xml.data_extraction_rules, "device-transfer", "include").isEmpty())
        val excluded = rules(R.xml.data_extraction_rules, "device-transfer", "exclude")
        countFiles.forEach { file -> assertTrue(file, "database" to file in excluded) }
        // The learned words and blocks sit in the preferences that both backups include.
        assertTrue("sharedpref" to "." in rules(R.xml.backup_rules, "full-backup-content", "include"))
        assertTrue("sharedpref" to "." in rules(R.xml.data_extraction_rules, "cloud-backup", "include"))
    }

    private fun rules(xml: Int, section: String, tag: String): List<Pair<String, String>> {
        val parser = context.resources.getXml(xml)
        val found = mutableListOf<Pair<String, String>>()
        var inSection = false
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> when {
                    parser.name == section -> inSection = true
                    inSection && parser.name == tag -> found += parser.getAttributeValue(null, "domain") to
                        parser.getAttributeValue(null, "path")
                }
                XmlPullParser.END_TAG -> if (parser.name == section) inSection = false
            }
        }
        return found
    }

    private fun readEntries(archive: File): Map<String, String> {
        val entries = mutableMapOf<String, String>()
        ZipInputStream(FileInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) entries[entry.name] = zip.readBytes().toString(Charsets.ISO_8859_1)
            }
        }
        return entries
    }

    private companion object {
        const val COUNTED = "quintaxcount"
        const val LEARNED = "Zorblax"
        const val REMOVED = "removedword"
    }
}
