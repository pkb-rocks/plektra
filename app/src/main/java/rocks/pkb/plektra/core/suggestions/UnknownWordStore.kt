package rocks.pkb.plektra.core.suggestions

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import rocks.pkb.plektra.SettingsManager

/**
 * Counts of unknown words that are not learned yet, in a database of their own that no backup,
 * export or device transfer takes along (see res/xml/data_extraction_rules.xml); they are a
 * record of typing and stay on this device. Removal blocks are a dictionary decision instead:
 * they live next to the user dictionary in the preferences and are backed up with it, so that a
 * restored device does not learn removed words again.
 */
class UnknownWordStore(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DATABASE_NAME,
    null,
    DATABASE_VERSION
), UnknownWordStatsRepository {

    private val appContext = context.applicationContext

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_COUNTS (
                $COL_LOCALE TEXT NOT NULL,
                $COL_WORD_KEY TEXT NOT NULL,
                $COL_SPELLING TEXT NOT NULL,
                $COL_COUNT INTEGER NOT NULL,
                $COL_LAST_SEEN INTEGER NOT NULL,
                PRIMARY KEY ($COL_LOCALE, $COL_WORD_KEY)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX ${TABLE_COUNTS}_age ON $TABLE_COUNTS ($COL_LAST_SEEN)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    override fun recordUnknownWord(
        locale: String,
        key: String,
        spelling: String,
        keepStoredSpelling: Boolean,
        nowMs: Long
    ): UnknownWordCount? {
        if (isUnknownWordBlocked(key)) return null
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertWithOnConflict(
                TABLE_COUNTS,
                null,
                ContentValues().apply {
                    put(COL_LOCALE, locale)
                    put(COL_WORD_KEY, key)
                    put(COL_SPELLING, spelling)
                    put(COL_COUNT, 0)
                    put(COL_LAST_SEEN, nowMs)
                },
                SQLiteDatabase.CONFLICT_IGNORE
            )
            if (keepStoredSpelling) {
                db.execSQL(
                    "UPDATE $TABLE_COUNTS SET $COL_COUNT = $COL_COUNT + 1, $COL_LAST_SEEN = ? " +
                        "WHERE $COL_LOCALE = ? AND $COL_WORD_KEY = ?",
                    arrayOf(nowMs, locale, key)
                )
            } else {
                db.execSQL(
                    "UPDATE $TABLE_COUNTS SET $COL_COUNT = $COL_COUNT + 1, $COL_LAST_SEEN = ?, " +
                        "$COL_SPELLING = ? WHERE $COL_LOCALE = ? AND $COL_WORD_KEY = ?",
                    arrayOf(nowMs, spelling, locale, key)
                )
            }
            val result = readCount(db, locale, key)
            // Least recently seen words go first once the table outgrows its limit.
            db.execSQL(
                "DELETE FROM $TABLE_COUNTS WHERE rowid IN (SELECT rowid FROM $TABLE_COUNTS " +
                    "ORDER BY $COL_LAST_SEEN DESC, rowid DESC LIMIT -1 OFFSET $MAX_UNKNOWN_WORDS)"
            )
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    override fun unknownWordCount(locale: String, key: String): UnknownWordCount? =
        readCount(readableDatabase, locale, key)

    override fun forgetUnknownWord(key: String) {
        writableDatabase.delete(TABLE_COUNTS, "$COL_WORD_KEY = ?", arrayOf(key))
    }

    override fun clearUnknownWordCounts() {
        writableDatabase.delete(TABLE_COUNTS, null, null)
    }

    override fun blockUnknownWord(key: String, nowMs: Long) {
        forgetUnknownWord(key)
        updateBlocks { keys ->
            keys.remove(key)
            keys.add(key)
            while (keys.size > MAX_BLOCKED_WORDS) keys.removeAt(0)
        }
    }

    override fun unblockUnknownWord(key: String) {
        updateBlocks { keys -> keys.remove(key) }
    }

    override fun isUnknownWordBlocked(key: String): Boolean = synchronized(blockLock) { key in readBlocks() }

    private fun updateBlocks(change: (MutableList<String>) -> Unit) = synchronized(blockLock) {
        val keys = readBlocks().toMutableList()
        val before = keys.toList()
        change(keys)
        if (keys == before) return@synchronized
        val editor = SettingsManager.getPreferences(appContext).edit()
        if (keys.isEmpty()) {
            editor.remove(KEY_BLOCKED_WORDS)
        } else {
            editor.putString(KEY_BLOCKED_WORDS, JSONArray(keys).toString())
        }
        editor.apply()
    }

    /** Oldest block first. A damaged value reads as no blocks rather than failing typing. */
    private fun readBlocks(): List<String> {
        val raw = SettingsManager.getPreferences(appContext).getString(KEY_BLOCKED_WORDS, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index -> array.optString(index).takeIf { it.isNotEmpty() } }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun readCount(db: SQLiteDatabase, locale: String, key: String): UnknownWordCount? =
        db.query(
            TABLE_COUNTS,
            arrayOf(COL_SPELLING, COL_COUNT),
            "$COL_LOCALE = ? AND $COL_WORD_KEY = ?",
            arrayOf(locale, key),
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else UnknownWordCount(cursor.getString(0), cursor.getInt(1))
        }

    companion object {
        /** Named in res/xml/data_extraction_rules.xml; keep both in step. */
        const val DATABASE_NAME = "unknown_word_counts.db"
        private const val DATABASE_VERSION = 1
        internal const val MAX_UNKNOWN_WORDS = 2_000
        internal const val MAX_BLOCKED_WORDS = 1_000
        /** Backed up with the user dictionary, see BackupContract. */
        const val KEY_BLOCKED_WORDS = "user_dictionary_blocked_words"
        private const val TABLE_COUNTS = "unknown_words"
        private const val COL_LOCALE = "locale"
        private const val COL_WORD_KEY = "word_key"
        private const val COL_SPELLING = "spelling"
        private const val COL_COUNT = "count"
        private const val COL_LAST_SEEN = "last_seen"
        private val blockLock = Any()

        @Volatile private var shared: UnknownWordStore? = null
        @Volatile private var sharedContext: Context? = null

        /** One helper per application for the keyboard, the dictionary page and removals. */
        fun shared(context: Context): UnknownWordStore {
            val appContext = context.applicationContext
            synchronized(this) {
                val existing = shared
                if (existing != null && sharedContext === appContext) return existing
                return UnknownWordStore(appContext).also {
                    shared = it
                    sharedContext = appContext
                }
            }
        }
    }
}
