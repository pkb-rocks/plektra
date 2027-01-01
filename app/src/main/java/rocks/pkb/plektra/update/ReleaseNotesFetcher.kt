package rocks.pkb.plektra.update

import android.content.Context
import android.os.Handler
import android.os.Looper
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException

private const val RELEASE_NOTES_BASE_URL = "https://pkb.rocks/releases"

private val releaseNotesClient = OkHttpClient()
private val releaseNotesHandler = Handler(Looper.getMainLooper())

data class ReleaseNotesSummary(
    val version: String,
    val title: String,
    val highlights: List<String>,
    val improvements: List<String> = emptyList(),
    val bugFixes: List<String> = emptyList(),
    val docsUrl: String = "https://pkb.rocks/"
) {
    companion object {
        fun fallback(context: Context, version: String, languageTag: String): ReleaseNotesSummary {
            val release = normalizeReleaseNotesVersion(version)
            val language = normalizeReleaseNotesLanguage(languageTag)
            // Package the same localized JSON served by pkb.rocks. An unavailable translation
            // must never replace a localized bundled summary with an older release.
            for (locale in listOf(language, "en").distinct()) {
                val json = try {
                    context.assets.open("releases/$release/$locale.json").bufferedReader().use { it.readText() }
                } catch (_: IOException) {
                    continue
                }
                parseReleaseNotesJson(json, release)?.let { return it }
            }
            return ReleaseNotesSummary(release, "Plektra $release", emptyList())
        }
    }
}

fun fetchReleaseNotesForVersion(
    version: String,
    languageTag: String,
    callback: (ReleaseNotesSummary?) -> Unit
) {
    val normalizedVersion = normalizeReleaseNotesVersion(version)
    if (normalizedVersion.isBlank()) {
        postReleaseNotes(callback, null)
        return
    }

    val language = normalizeReleaseNotesLanguage(languageTag)
    val request = Request.Builder()
        .url("$RELEASE_NOTES_BASE_URL/$normalizedVersion/$language.json")
        .header("Accept", "application/json")
        .build()

    releaseNotesClient.newCall(request).enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            postReleaseNotes(callback, null)
        }

        override fun onResponse(call: Call, response: Response) {
            val notes = try {
                response.use {
                    val source = it.body?.source()
                    if (!it.isSuccessful || source == null || source.request(65537)) null
                    else parseReleaseNotesJson(source.readUtf8(), normalizedVersion)
                }
            } catch (_: IOException) {
                null
            }
            postReleaseNotes(callback, notes)
        }
    })
}

internal fun parseReleaseNotesJson(body: String, expectedVersion: String): ReleaseNotesSummary? {
    return runCatching {
        val json = JSONObject(body)
        val version = json.getString("version")
        if (normalizeReleaseVersion(version) != expectedVersion) return@runCatching null

        val highlights = parseStringArray(json, "highlights", 8)
        if (highlights.isEmpty()) return@runCatching null

        ReleaseNotesSummary(
            version = version,
            title = json.optString("title").takeIf(String::isNotBlank) ?: "Plektra $version",
            highlights = highlights,
            improvements = parseStringArray(json, "improvements", 8),
            bugFixes = parseStringArray(json, "bugFixes", 12),
            docsUrl = json.optString("docsUrl")
                .takeIf { it.startsWith("https://pkb.rocks/") }
                ?: "https://pkb.rocks/"
        )
    }.getOrNull()
}

private fun parseStringArray(json: JSONObject, key: String, limit: Int): List<String> {
    val array = json.optJSONArray(key) ?: return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val value = array.optString(index).trim()
            if (value.isNotBlank()) add(value)
            if (size >= limit) break
        }
    }
}

private fun normalizeReleaseNotesLanguage(languageTag: String): String {
    val language = languageTag
        .substringBefore('-')
        .substringBefore('_')
        .lowercase()
        .filter { it in 'a'..'z' }
    return language.ifBlank { "en" }
}

private fun postReleaseNotes(
    callback: (ReleaseNotesSummary?) -> Unit,
    summary: ReleaseNotesSummary?
) {
    releaseNotesHandler.post {
        callback(summary)
    }
}
