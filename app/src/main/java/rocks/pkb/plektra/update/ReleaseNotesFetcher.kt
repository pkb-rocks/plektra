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
                title = when (language) {
                    "de" -> "Plektra $version"
                    "it" -> "Plektra $version"
                    else -> "Plektra $version"
                },
                highlights = when (language) {
                    "de" -> listOf(
                        "Die Nightly enthält ein lokales deutsch-englisches ONNX-Modell für aktivierte Vorschläge und automatische Korrektur. Vorhandene Schalter bleiben unverändert.",
                        "Das neue Tipptraining bietet Übungstexte, Tastenkalibrierung und freiwilliges, verschlüsseltes Teilen von Sitzungen.",
                        "Textbausteine unterstützen dynamische Platzhalter wie {date}, {time} und {clipboard}."
                    )
                    "it" -> listOf(
                        "La Nightly include un modello ONNX locale tedesco-inglese per suggerimenti e correzione automatica già attivi. Le impostazioni esistenti restano invariate.",
                        "Il nuovo allenamento di digitazione offre testi di pratica, calibrazione dei tasti e condivisione crittografata facoltativa delle sessioni.",
                        "Gli snippet supportano segnaposto dinamici come {date}, {time} e {clipboard}."
                    )
                    else -> listOf(
                        "Nightly includes an offline German-English ONNX model for enabled suggestions and automatic correction. Existing feature switches remain unchanged.",
                        "Guided typing training adds practice texts, key calibration, and optional encrypted session sharing.",
                        "Text snippets now support dynamic placeholders such as {date}, {time}, and {clipboard}."
                    )
                },
                improvements = when (language) {
                    "de" -> listOf(
                        "Überarbeitete Keyboard- und Settings-Engine mit kompakteren und zweispaltigen Ansichten sowie konfigurierbaren Release-Erinnerungen.",
                        "T2E-Tastaturbeleuchtung kann dem Display folgen; rumänischer Wörterbuchimport und verbesserte Tastaturleiste, Suchfelder und Quick Launcher."
                    )
                    "it" -> listOf(
                        "Motore tastiera e impostazioni rinnovati con viste compatte e a due colonne e promemoria di rilascio configurabili.",
                        "La retroilluminazione T2E può seguire il display; aggiunti importazione del dizionario rumeno e miglioramenti a barra, ricerca e Quick Launcher."
                    )
                    else -> listOf(
                        "Refactored keyboard and settings engines with compact and two-column layouts plus configurable release reminders.",
                        "T2E keyboard backlight can follow the display; adds Romanian dictionary import and refinements to the keyboard bar, search fields, and Quick Launcher."
                    )
                },
                bugFixes = when (language) {
                    "de" -> listOf("Korrekturen bei Satzanfang, Leerzeichen, Vorschlagsübernahme, benutzerdefinierten Varianten und Backup-Wiederherstellung.")
                    "it" -> listOf("Correzioni per inizio frase, spazi, accettazione dei suggerimenti, varianti personalizzate e ripristino dei backup.")
                    else -> listOf("Fixes for sentence-start handling, spacing, suggestion acceptance refresh, custom variations, and backup restore.")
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
