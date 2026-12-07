package rocks.pkb.plektra.core.suggestions

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import rocks.pkb.plektra.SettingsManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class UnknownWordStoreTest {

    private lateinit var context: Context
    private lateinit var store: UnknownWordStore

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        SettingsManager.getPreferences(context).edit().clear().commit()
        store = UnknownWordStore(context).apply { clearUnknownWordCounts() }
    }

    @After
    fun tearDown() {
        store.clearUnknownWordCounts()
        store.close()
        SettingsManager.getPreferences(context).edit().clear().commit()
    }

    @Test
    fun countsLiveInTheirOwnDatabase() {
        store.recordUnknownWord("de-DE", "plektra", "plektra", false, 1L)
        assertTrue(context.getDatabasePath(UnknownWordStore.DATABASE_NAME).exists())
        assertEquals("unknown_word_counts.db", UnknownWordStore.DATABASE_NAME)
    }

    @Test
    fun countsAddUpPerLanguageAndKey() {
        assertEquals(1, store.recordUnknownWord("de-DE", "plektra", "plektra", false, 1L)?.count)
        assertEquals(2, store.recordUnknownWord("de-DE", "plektra", "Plektra", false, 2L)?.count)
        assertEquals(1, store.recordUnknownWord("en-US", "plektra", "plektra", false, 3L)?.count)

        assertEquals(UnknownWordCount("Plektra", 2), store.unknownWordCount("de-DE", "plektra"))
        assertEquals(UnknownWordCount("plektra", 1), store.unknownWordCount("en-US", "plektra"))
        assertNull(store.unknownWordCount("it-IT", "plektra"))
    }

    @Test
    fun spellingThatMayComeFromAutomaticCapitalsKeepsTheStoredOne() {
        store.recordUnknownWord("de-DE", "plektra", "Plektra", keepStoredSpelling = true, nowMs = 1L)
        assertEquals("Plektra", store.unknownWordCount("de-DE", "plektra")?.spelling)

        store.recordUnknownWord("de-DE", "plektra", "plektra", keepStoredSpelling = false, nowMs = 2L)
        store.recordUnknownWord("de-DE", "plektra", "PLEKTRA", keepStoredSpelling = true, nowMs = 3L)

        assertEquals(UnknownWordCount("plektra", 3), store.unknownWordCount("de-DE", "plektra"))
    }

    @Test
    fun forgetDropsTheKeyInEveryLanguage() {
        store.recordUnknownWord("de-DE", "plektra", "plektra", false, 1L)
        store.recordUnknownWord("en-US", "plektra", "plektra", false, 1L)
        store.recordUnknownWord("en-US", "zorblax", "zorblax", false, 1L)

        store.forgetUnknownWord("plektra")

        assertNull(store.unknownWordCount("de-DE", "plektra"))
        assertNull(store.unknownWordCount("en-US", "plektra"))
        assertNotNull(store.unknownWordCount("en-US", "zorblax"))
    }

    @Test
    fun blockResetsCountsAndRefusesNewOnesUntilUnblocked() {
        store.recordUnknownWord("de-DE", "plektra", "plektra", false, 1L)

        store.blockUnknownWord("plektra", 2L)

        assertTrue(store.isUnknownWordBlocked("plektra"))
        assertNull(store.unknownWordCount("de-DE", "plektra"))
        assertNull(store.recordUnknownWord("de-DE", "plektra", "plektra", false, 3L))
        assertNull(store.unknownWordCount("de-DE", "plektra"))

        store.unblockUnknownWord("plektra")

        assertFalse(store.isUnknownWordBlocked("plektra"))
        assertEquals(1, store.recordUnknownWord("de-DE", "plektra", "plektra", false, 4L)?.count)
    }

    @Test
    fun blocksAreKeptWithTheUserDictionaryPreferencesAndSurviveANewStore() {
        store.blockUnknownWord("plektra", 1L)

        val raw = SettingsManager.getPreferences(context).getString(UnknownWordStore.KEY_BLOCKED_WORDS, null)
        assertEquals("[\"plektra\"]", raw)
        // A restored preference file brings its blocks along.
        val restored = UnknownWordStore(context)
        assertTrue(restored.isUnknownWordBlocked("plektra"))
        restored.close()

        store.unblockUnknownWord("plektra")
        assertFalse(SettingsManager.getPreferences(context).contains(UnknownWordStore.KEY_BLOCKED_WORDS))
    }

    @Test
    fun countsAndBlocksKeepOnlyTheMostRecentWords() {
        val limit = UnknownWordStore.MAX_UNKNOWN_WORDS
        for (i in 0..limit) {
            store.recordUnknownWord("de-DE", "word$i", "word$i", false, nowMs = i.toLong())
        }
        // The oldest word made room for the newest one.
        assertNull(store.unknownWordCount("de-DE", "word0"))
        assertNotNull(store.unknownWordCount("de-DE", "word1"))
        assertNotNull(store.unknownWordCount("de-DE", "word$limit"))

        // A use refreshes a word, so the next trim drops the next-oldest instead.
        store.recordUnknownWord("de-DE", "word1", "word1", false, nowMs = limit + 1L)
        store.recordUnknownWord("de-DE", "fresh", "fresh", false, nowMs = limit + 2L)
        assertEquals(2, store.unknownWordCount("de-DE", "word1")?.count)
        assertNull(store.unknownWordCount("de-DE", "word2"))

        val blockLimit = UnknownWordStore.MAX_BLOCKED_WORDS
        for (i in 0..blockLimit) store.blockUnknownWord("blocked$i", nowMs = i.toLong())
        assertFalse(store.isUnknownWordBlocked("blocked0"))
        assertTrue(store.isUnknownWordBlocked("blocked1"))
        assertTrue(store.isUnknownWordBlocked("blocked$blockLimit"))
        // Blocking again moves a word to the newest end.
        store.blockUnknownWord("blocked1", nowMs = blockLimit + 1L)
        store.blockUnknownWord("blocked-new", nowMs = blockLimit + 2L)
        assertTrue(store.isUnknownWordBlocked("blocked1"))
        assertFalse(store.isUnknownWordBlocked("blocked2"))
    }

    @Test
    fun clearingLearnedDataRemovesCountsButKeepsRemovalBlocks() {
        store.recordUnknownWord("de-DE", "plektra", "plektra", false, 1L)
        store.blockUnknownWord("zorblax", 1L)

        store.clearUnknownWordCounts()

        assertNull(store.unknownWordCount("de-DE", "plektra"))
        assertTrue(store.isUnknownWordBlocked("zorblax"))
    }

    @Test
    fun damagedBlockListReadsAsEmpty() {
        SettingsManager.getPreferences(context).edit()
            .putString(UnknownWordStore.KEY_BLOCKED_WORDS, "{broken")
            .commit()
        assertFalse(store.isUnknownWordBlocked("plektra"))
        assertEquals(1, store.recordUnknownWord("de-DE", "plektra", "plektra", false, 1L)?.count)
    }
}
