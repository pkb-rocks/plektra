package rocks.pkb.plektra.dictionaries

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import rocks.pkb.plektra.core.suggestions.DictionaryIndex

private const val TAG = "DictionaryRepositoryManager"
private const val MANIFEST_URL = "https://pkb.rocks/plektra-dict/dicts-manifest.json"
private val client = OkHttpClient.Builder().followSslRedirects(false).build()
private val dictionaryAsset = Regex(
    """https://github\.com/pkb-rocks/plektra-dict/releases/download/v[1-9][0-9]*/([a-zA-Z0-9_-]+\.dict)"""
)

@Serializable
data class DictionaryManifest(
    @SerialName("schemaVersion") val schemaVersion: Int,
    @SerialName("generatedAt") val generatedAt: String,
    @SerialName("releaseTag") val releaseTag: String,
    @SerialName("items") val items: List<DictionaryItem>
)

@Serializable
data class DictionaryItem(
    @SerialName("id") val id: String,
    @SerialName("filename") val filename: String,
    @SerialName("url") val url: String,
    @SerialName("bytes") val bytes: Long,
    @SerialName("sha256") val sha256: String,
    @SerialName("updatedAt") val updatedAt: String,
    @SerialName("name") val name: String,
    @SerialName("shortDescription") val shortDescription: String,
    @SerialName("languageTag") val languageTag: String
)

sealed class DownloadResult {
    data class Success(val fileName: String) : DownloadResult()
    object NetworkError : DownloadResult()
    object InvalidFormat : DownloadResult()
    object HashMismatch : DownloadResult()
    object CopyError : DownloadResult()
}

object DictionaryRepositoryManager {
    private val manifestJson = Json { ignoreUnknownKeys = true }
    const val ACTION_DICTIONARIES_CHANGED = "rocks.pkb.plektra.ACTION_DICTIONARIES_CHANGED"

    fun notifyDictionariesChanged(context: Context) {
        context.sendBroadcast(android.content.Intent(ACTION_DICTIONARIES_CHANGED).setPackage(context.packageName))
    }

    fun offlineCatalog(context: Context): DictionaryManifest =
        context.assets.open("common/dictionary_catalog.json").bufferedReader().use {
            manifestJson.decodeFromString<DictionaryManifest>(it.readText())
        }

    
    /**
     * Fetches the dictionary manifest from the online repository.
     */
    suspend fun fetchManifest(): Result<DictionaryManifest> = withContext(Dispatchers.IO) {
        try {
            Log.d(TAG, "Fetching manifest from: $MANIFEST_URL")
            val request = Request.Builder()
                .url(MANIFEST_URL)
                .header("Accept", "application/json")
                .build()
            
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext Result.failure(IOException("HTTP ${response.code}"))
                val source = response.body?.source() ?: return@withContext Result.failure(IOException("Missing catalog"))
                require(!source.request(2L * 1024 * 1024 + 1)) { "Dictionary catalog too large" }
                val manifest = manifestJson.decodeFromString<DictionaryManifest>(source.readUtf8())
                require(manifest.schemaVersion == 1 && manifest.items.all(::isValidItem))
                Result.success(manifest)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SerializationException) {
            Log.e(TAG, "Failed to parse manifest", e)
            Result.failure(e)
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching manifest", e)
            Result.failure(e)
        }
    }
    
    internal fun isValidItem(item: DictionaryItem): Boolean =
        dictionaryAsset.matchEntire(item.url)?.groupValues?.get(1) == item.filename &&
            item.bytes in 1..64L * 1024 * 1024 && item.sha256.matches(Regex("[a-fA-F0-9]{64}"))

    /** Keep a working dictionary in place until the complete replacement passes verification. */
    suspend fun downloadDictionary(
        context: Context,
        item: DictionaryItem,
        onProgress: ((Long, Long) -> Unit)? = null,
        onlyIfMissing: Boolean = false
    ): DownloadResult = withContext(Dispatchers.IO) {
        if (!isValidItem(item)) return@withContext DownloadResult.InvalidFormat
        val destDir = File(context.filesDir, "dictionaries_serialized/custom")
        if (!destDir.mkdirs() && !destDir.isDirectory) return@withContext DownloadResult.CopyError
        val destFile = File(destDir, item.filename)
        if (onlyIfMissing && destFile.isFile) return@withContext DownloadResult.Success(destFile.name)
        val staged = try {
            File.createTempFile("dictionary-", ".tmp", destDir)
        } catch (_: IOException) {
            return@withContext DownloadResult.CopyError
        }

        try {
            val request = Request.Builder().url(item.url).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext DownloadResult.NetworkError
                val body = response.body ?: return@withContext DownloadResult.NetworkError
                if (body.contentLength() >= 0 && body.contentLength() != item.bytes) {
                    return@withContext DownloadResult.InvalidFormat
                }
                body.byteStream().use { input ->
                    staged.outputStream().buffered().use { output ->
                        val buffer = ByteArray(16384)
                        var bytes = 0L
                        while (true) {
                            ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            bytes += read
                            if (bytes > item.bytes) return@withContext DownloadResult.InvalidFormat
                            output.write(buffer, 0, read)
                            onProgress?.invoke(bytes, item.bytes)
                        }
                    }
                }
            }
            if (staged.length() != item.bytes || !calculateSHA256(staged).equals(item.sha256, ignoreCase = true)) {
                return@withContext DownloadResult.HashMismatch
            }
            staged.inputStream().use { StreamingDictionaryValidator.validate(it, emptySet(), checkpoint = { ensureActive() }) }
            ensureActive()
            if (publishDictionary(staged, destFile, onlyIfMissing)) notifyDictionariesChanged(context)
            DownloadResult.Success(destFile.name)
        } catch (e: CancellationException) {
            throw e
        } catch (_: SerializationException) {
            DownloadResult.InvalidFormat
        } catch (_: IOException) {
            DownloadResult.NetworkError
        } catch (_: Exception) {
            DownloadResult.CopyError
        } finally {
            staged.delete()
        }
    }

    /** The caller drops the staging name in finally. A concurrent import always wins over a pack. */
    internal fun publishDictionary(staged: File, target: File, onlyIfMissing: Boolean): Boolean {
        if (onlyIfMissing) {
            try {
                Files.createLink(target.toPath(), staged.toPath())
            } catch (e: FileAlreadyExistsException) {
                if (target.isFile) return false
                throw e
            }
        } else {
            Files.move(staged.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        return true
    }

    /**
     * Calculates SHA256 hash of a file.
     */
    private fun calculateSHA256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            var bytesRead: Int
            while (input.read(buffer).also { bytesRead = it } != -1) {
                digest.update(buffer, 0, bytesRead)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    
    /**
     * Validates that the stream contains a valid dictionary format.
     */
    @OptIn(ExperimentalSerializationApi::class)
    internal fun validateDictionaryStream(input: InputStream) {
        val bytes = input.readBytes()
        val isJson = bytes.isNotEmpty() && bytes[0] == '{'.code.toByte()
        if (isJson) {
            val json = Json { ignoreUnknownKeys = true }
            json.decodeFromString<DictionaryIndex>(bytes.decodeToString())
        } else {
            Cbor.decodeFromByteArray<DictionaryIndex>(bytes)
        }
    }
    
    /**
     * Formats file size in human-readable format.
     */
    fun formatFileSize(bytes: Long): String {
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        return when {
            mb >= 1 -> "%.1f MB".format(mb)
            kb >= 1 -> "%.1f KB".format(kb)
            else -> "$bytes B"
        }
    }
    
    /**
     * Extracts language code from filename (e.g., "en_base.dict" -> "en").
     */
    fun extractLanguageCode(filename: String): String {
        return filename.removeSuffix("_base.dict").removeSuffix(".dict")
    }
}
