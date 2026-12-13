package rocks.pkb.plektra.update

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
        fun fallback(version: String, languageTag: String = "en"): ReleaseNotesSummary {
            val language = normalizeReleaseNotesLanguage(languageTag)
            return ReleaseNotesSummary(
                version = version,
                title = "Plektra $version",
                highlights = when (language) {
                    "de" -> listOf(
                        "Wähle deine Schreibsprachen. Die Wörterbücher funktionieren sofort. In den Sprachpaketen kannst du ein Modell für eine oder zwei Sprachen laden und offline nutzen.",
                        "Dein persönliches Wörterbuch kann häufig verwendete Wörter direkt auf dem Gerät lernen.",
                        "Trainiere Tempo und Genauigkeit in 19 Sprachen."
                    )
                    "it" -> listOf(
                        "Scegli le lingue in cui scrivi. I dizionari sono subito disponibili. Scarica un modello per una o due lingue dai pacchetti lingua e usalo anche offline.",
                        "Il dizionario personale può imparare sul dispositivo le parole che usi spesso.",
                        "Esercita velocità e precisione in 19 lingue."
                    )
                    else -> listOf(
                        "Choose the languages you type in. The built-in dictionaries work straight away. Download a model for one or two languages from Language packs to use it offline.",
                        "Your personal dictionary can learn the words you use often, right on your device.",
                        "Practice speed and accuracy in 19 languages."
                    )
                },
                improvements = when (language) {
                    "de" -> listOf(
                        "Mit der physischen Tastatur kannst du die schmale Leiste verwenden oder die ganze Bildschirmfläche für deine App freihalten.",
                        "Über das Teilen-Menü kannst du Texte und Dateien übernehmen. Textbausteine unterstützen {date}, {time} und {clipboard}."
                    )
                    "it" -> listOf(
                        "Con la tastiera fisica puoi usare la barra compatta o lasciare tutto lo schermo alle tue app.",
                        "Ricevi testi e file dal menu di condivisione di Android. Gli snippet supportano {date}, {time} e {clipboard}."
                    )
                    else -> listOf(
                        "When you type on physical keys, use the slim bar or give the entire screen to your app.",
                        "Send text and files to Plektra from the Android share menu. Snippets support {date}, {time} and {clipboard}."
                    )
                },
                bugFixes = when (language) {
                    "de" -> listOf("Wenn du ein Wort markierst, siehst du die Vorschläge für dieses Wort. In Perplexity startet Enter mit der Standardeinstellung die Suche und Umschalt+Enter fügt einen Zeilenumbruch ein.")
                    "it" -> listOf("I suggerimenti seguono la parola selezionata. In Perplexity, con le impostazioni predefinite, Invio avvia la ricerca e Maiusc+Invio va a capo.")
                    else -> listOf("Suggestions follow the word you select. By default in Perplexity, Enter starts a search and Shift+Enter adds a line break.")
                },
                docsUrl = when (language) {
                    "de" -> "https://pkb.rocks/de/"
                    "it" -> "https://pkb.rocks/it/"
                    else -> "https://pkb.rocks/"
                }
            )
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

    val preferredLanguage = normalizeReleaseNotesLanguage(languageTag)
    fetchReleaseNotesFromDocs(
        normalizedVersion = normalizedVersion,
        language = preferredLanguage,
        allowEnglishFallback = preferredLanguage != "en",
        callback = callback
    )
}

private fun fetchReleaseNotesFromDocs(
    normalizedVersion: String,
    language: String,
    allowEnglishFallback: Boolean,
    callback: (ReleaseNotesSummary?) -> Unit
) {
    val request = Request.Builder()
        .url("$RELEASE_NOTES_BASE_URL/$normalizedVersion/$language.json")
        .header("Accept", "application/json")
        .build()

    releaseNotesClient.newCall(request).enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (allowEnglishFallback) {
                fetchReleaseNotesFromDocs(normalizedVersion, "en", false, callback)
            } else {
                postReleaseNotes(callback, null)
            }
        }

        override fun onResponse(call: Call, response: Response) {
            response.use { res ->
                if (!res.isSuccessful) {
                    if (allowEnglishFallback) {
                        fetchReleaseNotesFromDocs(normalizedVersion, "en", false, callback)
                    } else {
                        postReleaseNotes(callback, null)
                    }
                    return
                }

                val body = res.body?.string().orEmpty()
                if (body.isBlank()) {
                    postReleaseNotes(callback, null)
                    return
                }

                val notes = parseReleaseNotesJson(body, normalizedVersion)
                postReleaseNotes(callback, notes)
            }
        }
    })
}

private fun parseReleaseNotesJson(body: String, expectedVersion: String): ReleaseNotesSummary? {
    return runCatching {
        val json = JSONObject(body)
        val version = json.optString("version", expectedVersion).takeIf(String::isNotBlank) ?: expectedVersion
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
