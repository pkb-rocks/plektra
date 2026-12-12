package rocks.pkb.plektra.dictionaries

import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import rocks.pkb.plektra.core.suggestions.ByteLevelBpeTokenizer
import rocks.pkb.plektra.core.suggestions.OnnxLmReranker
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipInputStream

private const val TAG = "ModelRepositoryManager"
private const val MODELS_MANIFEST_URL = "https://pkb.rocks/plektra-dict/models-manifest.json"
private const val MODELS_SUBDIR = "models/plektra_lm"
private const val TOKENIZER_FILE_NAME = "tokenizer.json"
private const val MODEL_META_FILE_NAME = "model_meta.json"
private const val MAX_MANIFEST_BYTES = 2 * 1024 * 1024
private const val MAX_ZIP_DOWNLOAD_BYTES = 64L * 1024L * 1024L
private const val MAX_UNCOMPRESSED_BYTES = 128L * 1024L * 1024L
private val SAFE_MODEL_ID_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,47}$")

private const val MODEL_FILE_NAME = "model_stateless_int8.onnx"
private const val LEGACY_DISABLED = ".legacy-de-en-disabled"
private val STAGING_DIR = Regex("""\.staging_[a-z0-9][a-z0-9_-]{0,47}_-?[0-9]+""")
private const val INSTALL_RECEIPT = ".installed-sha256"
private const val RELEASE_BASE = "https://github.com/pkb-rocks/plektra-dict/releases/download/"
private val RELEASE_ASSET = Regex("""v([1-9][0-9]{0,8})/plektra_lm_([a-z0-9_-]+)\.zip""")
private val HASH = Regex("[a-fA-F0-9]{64}")
private val MODEL_ENTRIES = setOf(
    MODEL_FILE_NAME, TOKENIZER_FILE_NAME, MODEL_META_FILE_NAME, "LICENSE", "MODEL_CARD.md", "NOTICE", "NOTICE.md"
)

private val modelHttpClient = OkHttpClient.Builder().followSslRedirects(false).build()

@Serializable
data class ModelManifest(
    @SerialName("schemaVersion") val schemaVersion: Int,
    @SerialName("generatedAt") val generatedAt: String,
    @SerialName("releaseTag") val releaseTag: String,
    @SerialName("items") val items: List<ModelItem>
)

@Serializable
data class ModelItem(
    @SerialName("id") val id: String,
    @SerialName("filename") val filename: String,
    @SerialName("url") val url: String,
    @SerialName("bytes") val bytes: Long,
    @SerialName("sha256") val sha256: String,
    @SerialName("updatedAt") val updatedAt: String = "",
    @SerialName("name") val name: String,
    @SerialName("shortDescription") val shortDescription: String = "",
    @SerialName("languageTag") val languageTag: String = "",
    @SerialName("languages") val languages: List<String> = emptyList(),
    @SerialName("architecture") val architecture: String = "llama-27m-int8",
    @SerialName("license") val license: String = "GPL-3.0-only",
    @SerialName("upstreamCorpus") val upstreamCorpus: String = "Tatoeba (CC BY 2.0 FR)"
)

@Serializable
internal data class ModelBundleMeta(
    val id: String = "",
    val schemaVersion: Int = 1,
    val onnxFile: String = MODEL_FILE_NAME,
    val tokenizerFile: String = TOKENIZER_FILE_NAME,
    val onnxSha256: String = "",
    val tokenizerSha256: String = "",
    @SerialName("languages") val languages: List<String> = emptyList(),
    @SerialName("architecture") val architecture: String = "llama-27m-int8",
    @SerialName("license") val license: String = "GPL-3.0-only",
    @SerialName("upstreamCorpus") val upstreamCorpus: String = "Tatoeba (CC BY 2.0 FR)"
)

data class InstalledModel(
    val id: String,
    val dir: File,
    val languages: List<String>,
    val sizeBytes: Long,
    val lastModifiedMillis: Long = 0L,
    val isLegacyFlat: Boolean = false,
    val architecture: String = "llama-27m-int8",
    val license: String = "GPL-3.0-only",
    val sha256: String? = null,
    val releaseNumber: Int? = null
)

sealed class ModelDownloadResult {
    data class Success(val modelId: String) : ModelDownloadResult()
    object NetworkError : ModelDownloadResult()
    object HashMismatch : ModelDownloadResult()
    object InvalidFormat : ModelDownloadResult()
    object CopyError : ModelDownloadResult()
}

object ModelRepositoryManager {
    // A rescan during native validation must not delete an active installation.
    private val activeStages = mutableSetOf<File>()

    private val manifestJson = Json { ignoreUnknownKeys = true }
    const val ACTION_LM_MODELS_CHANGED = "rocks.pkb.plektra.ACTION_LM_MODELS_CHANGED"

    internal fun isLegacyDisabled(root: File) = File(root, LEGACY_DISABLED).exists()

    fun modelsRootDir(context: Context): File = File(context.filesDir, MODELS_SUBDIR)

    fun notifyModelsChanged(context: Context) {
        context.sendBroadcast(Intent(ACTION_LM_MODELS_CHANGED).setPackage(context.packageName))
    }

    fun offlineCatalog(context: Context): ModelManifest =
        try {
            context.assets.open("common/model_catalog.json").bufferedReader().use {
                parseManifest(it.readText())
            }
        } catch (e: Exception) {
            Log.w(TAG, "Offline model catalog unavailable: ${e.message}")
            ModelManifest(schemaVersion = 1, generatedAt = "", releaseTag = "", items = emptyList())
        }

    internal fun parseManifest(rawJson: String): ModelManifest {
        val catalog = manifestJson.decodeFromString<ModelManifest>(rawJson)
        require(catalog.schemaVersion == 1) { "Unsupported model catalog" }
        require(catalog.items.distinctBy { it.id }.size == catalog.items.size) { "Duplicate model ID" }
        require(catalog.items.all(::isValidItem)) { "Invalid model description" }
        return catalog
    }

    private fun isValidItem(item: ModelItem): Boolean =
        isValidModelId(item.id) && item.filename == "plektra_lm_${item.id}.zip" &&
            isAllowedDownloadUrl(item.url) && item.url.endsWith("/${item.filename}") &&
            item.bytes in 1..MAX_ZIP_DOWNLOAD_BYTES && HASH.matches(item.sha256) &&
            item.languages.isNotEmpty() && item.languages == inferLanguagesFromId(item.id) &&
            item.architecture == "llama-27m-int8"

    internal fun releaseNumber(url: String): Int? =
        RELEASE_ASSET.matchEntire(url.removePrefix(RELEASE_BASE))?.groupValues?.get(1)?.toIntOrNull()

    internal fun isValidModelId(id: String): Boolean = SAFE_MODEL_ID_REGEX.matches(id)

    internal fun isAllowedDownloadUrl(url: String): Boolean =
        url == MODELS_MANIFEST_URL || (url.startsWith(RELEASE_BASE) && releaseNumber(url) != null)

    suspend fun fetchManifest(manifestUrl: String = MODELS_MANIFEST_URL): Result<ModelManifest> =
        withContext(Dispatchers.IO) {
            if (!isAllowedDownloadUrl(manifestUrl)) {
                return@withContext Result.failure(IllegalArgumentException("Only HTTPS manifest URLs are allowed"))
            }
            try {
                val request = Request.Builder()
                    .url(manifestUrl)
                    .header("Accept", "application/json")
                    .build()
                modelHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(IOException("HTTP ${response.code}"))
                    }
                    val bodyStream = response.body?.byteStream()
                        ?: return@withContext Result.failure(IOException("Empty manifest response"))
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    bodyStream.use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            total += read
                            if (total > MAX_MANIFEST_BYTES) {
                                return@withContext Result.failure(IOException("Manifest exceeds max allowed size"))
                            }
                            out.write(buffer, 0, read)
                        }
                    }
                    val body = out.toString(Charsets.UTF_8.name())
                    if (body.isBlank()) {
                        return@withContext Result.failure(IOException("Empty manifest response"))
                    }
                    Result.success(parseManifest(body))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SerializationException) {
                Log.e(TAG, "Failed to parse models manifest", e)
                Result.failure(e)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to fetch models manifest", e)
                Result.failure(e)
            }
        }

    suspend fun downloadModel(
        context: Context,
        item: ModelItem,
        onProgress: ((Long, Long) -> Unit)? = null
    ): ModelDownloadResult = withContext(Dispatchers.IO) {
        if (!isValidItem(item)) return@withContext ModelDownloadResult.InvalidFormat
        val tempZip = try {
            val tempDir = File(context.cacheDir, "model_downloads").apply { mkdirs() }
            File.createTempFile("lm_${item.id}_", ".zip.tmp", tempDir)
        } catch (_: IOException) {
            return@withContext ModelDownloadResult.CopyError
        }
        try {
            val request = Request.Builder().url(item.url).build()
            modelHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.e(TAG, "Failed to download model ${item.id}: HTTP ${response.code}")
                    return@withContext ModelDownloadResult.NetworkError
                }
                if (!response.request.url.isHttps) {
                    Log.e(TAG, "Refused non-HTTPS redirect for model ${item.id}")
                    return@withContext ModelDownloadResult.InvalidFormat
                }
                val body = response.body ?: return@withContext ModelDownloadResult.NetworkError
                val contentLength = if (body.contentLength() > 0) body.contentLength() else item.bytes
                if (contentLength != item.bytes) {
                    return@withContext ModelDownloadResult.InvalidFormat
                }

                body.byteStream().use { input ->
                    tempZip.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var totalRead = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            totalRead += read
                            ensureActive()
                            if (totalRead > item.bytes) {
                                return@withContext ModelDownloadResult.InvalidFormat
                            }
                            output.write(buffer, 0, read)
                            onProgress?.invoke(totalRead, contentLength)
                        }
                    }
                }
            }

            ensureActive()
            if (tempZip.length() != item.bytes) return@withContext ModelDownloadResult.InvalidFormat
            val result = installModelZip(
                zipFile = tempZip,
                modelsRootDir = modelsRootDir(context),
                modelId = item.id,
                expectedSha256 = item.sha256,
                releaseNumber = releaseNumber(item.url),
                checkActive = { ensureActive() }
            )
            if (result is ModelDownloadResult.Success) {
                notifyModelsChanged(context)
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.e(TAG, "Network/IO error downloading model ${item.id}", e)
            ModelDownloadResult.NetworkError
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error downloading model ${item.id}", e)
            ModelDownloadResult.CopyError
        } finally {
            runCatching { tempZip.delete() }
        }
    }

    /**
     * Verifies SHA-256, extracts a model `.zip` safely (with strict zip-slip & size guards),
     * validates required model artifacts (`tokenizer.json` + non-empty `*.onnx`), and atomically
     * installs it under `<modelsRootDir>/<modelId>/`.
     */
    internal fun installModelZip(
        zipFile: File,
        modelsRootDir: File,
        modelId: String,
        expectedSha256: String,
        releaseNumber: Int? = null,
        validateModel: (File) -> Boolean = { OnnxLmReranker.validateModel(it) },
        checkActive: () -> Unit = {}
    ): ModelDownloadResult {
        if (!isValidModelId(modelId)) return ModelDownloadResult.InvalidFormat
        if (!HASH.matches(expectedSha256) || zipFile.length() > MAX_ZIP_DOWNLOAD_BYTES) {
            return ModelDownloadResult.InvalidFormat
        }
        if (!zipFile.isFile) return ModelDownloadResult.CopyError

        val actualHash = try {
            calculateSha256(zipFile)
        } catch (_: IOException) {
            return ModelDownloadResult.CopyError
        }
        if (!actualHash.equals(expectedSha256, ignoreCase = true)) {
            return ModelDownloadResult.HashMismatch
        }

        if (!modelsRootDir.mkdirs() && !modelsRootDir.isDirectory) {
            return ModelDownloadResult.CopyError
        }

        val stagingDir = File(modelsRootDir, ".staging_${modelId}_${System.nanoTime()}")
        synchronized(this) {
            if (!stagingDir.mkdirs()) return ModelDownloadResult.CopyError
            activeStages.add(stagingDir.absoluteFile)
        }

        try {
            val stagingCanonical = stagingDir.canonicalPath + File.separator
            val entries = mutableSetOf<String>()
            var totalUncompressed = 0L

            ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    checkActive()
                    val rawName = entry.name
                    if (entry.isDirectory || rawName !in MODEL_ENTRIES || !entries.add(rawName)) {
                        return ModelDownloadResult.InvalidFormat
                    }
                    val outFile = File(stagingDir, rawName)
                    if (!outFile.canonicalPath.startsWith(stagingCanonical)) {
                        return ModelDownloadResult.InvalidFormat
                    }
                    outFile.outputStream().buffered().use { output ->
                        var size = 0L
                        while (true) {
                            checkActive()
                            val read = zis.read(buffer)
                            if (read == -1) break
                            size += read
                            if (rawName != MODEL_FILE_NAME && size > MAX_MANIFEST_BYTES) {
                                return ModelDownloadResult.InvalidFormat
                            }
                            totalUncompressed += read
                            if (totalUncompressed > MAX_UNCOMPRESSED_BYTES) {
                                return ModelDownloadResult.InvalidFormat
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                    zis.closeEntry()
                }
            }

            val meta = readBundleMeta(stagingDir) ?: return ModelDownloadResult.InvalidFormat
            val weights = File(stagingDir, MODEL_FILE_NAME)
            val tokenizer = File(stagingDir, TOKENIZER_FILE_NAME)
            if (meta.schemaVersion != 1 || meta.id != modelId || meta.languages != inferLanguagesFromId(modelId) ||
                meta.languages.isEmpty() || meta.architecture != "llama-27m-int8" ||
                meta.onnxFile != MODEL_FILE_NAME || meta.tokenizerFile != TOKENIZER_FILE_NAME ||
                !weights.isFile || !tokenizer.isFile || weights.length() == 0L ||
                !calculateSha256(weights).equals(meta.onnxSha256, ignoreCase = true) ||
                !calculateSha256(tokenizer).equals(meta.tokenizerSha256, ignoreCase = true)
            ) return ModelDownloadResult.InvalidFormat

            ByteLevelBpeTokenizer.fromFile(tokenizer)
            checkActive()
            if (!validateModel(stagingDir)) return ModelDownloadResult.InvalidFormat
            File(stagingDir, INSTALL_RECEIPT).writeText("$actualHash\n${releaseNumber ?: ""}\n")
            checkActive()
            return publish(stagingDir, modelsRootDir, modelId, releaseNumber)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            return ModelDownloadResult.CopyError
        } catch (_: Exception) {
            return ModelDownloadResult.InvalidFormat
        } finally {
            synchronized(this) { activeStages.remove(stagingDir.absoluteFile) }
            if (stagingDir.exists()) stagingDir.deleteRecursively()
        }
    }

    // Only the directory swap needs exclusive access. An interrupted update can be recovered
    // without treating the previous, still working package as a new download.
    @Synchronized
    private fun publish(staged: File, root: File, id: String, release: Int?): ModelDownloadResult {
        val current = File(root, id)
        val backup = File(root, ".backup_$id")
        if (!recover(root, id)) return ModelDownloadResult.CopyError
        val previous = receipt(current).second
        if (previous != null && release != null && release < previous) return ModelDownloadResult.InvalidFormat
        if (current.exists() && !current.renameTo(backup)) return ModelDownloadResult.CopyError
        if (!staged.renameTo(current)) {
            if (backup.exists()) backup.renameTo(current)
            return ModelDownloadResult.CopyError
        }
        if (backup.exists()) backup.deleteRecursively()
        return ModelDownloadResult.Success(id)
    }

    private fun recover(root: File, id: String): Boolean {
        val backup = File(root, ".backup_$id")
        if (!backup.isDirectory) return true
        val current = File(root, id)
        return if (!current.exists()) backup.renameTo(current) else backup.deleteRecursively()
    }

    private fun receipt(dir: File): Pair<String?, Int?> {
        val lines = runCatching { File(dir, INSTALL_RECEIPT).readLines() }.getOrNull()
        return lines?.firstOrNull()?.takeIf(HASH::matches) to lines?.getOrNull(1)?.toIntOrNull()
    }

    fun listInstalledModels(context: Context): List<InstalledModel> =
        listInstalledModels(modelsRootDir(context))

    @Synchronized
    internal fun listInstalledModels(modelsRootDir: File): List<InstalledModel> {
        if (!modelsRootDir.isDirectory) return emptyList()
        modelsRootDir.listFiles()?.filter {
            it.isDirectory && STAGING_DIR.matches(it.name) && it.absoluteFile !in activeStages
        }?.forEach { it.deleteRecursively() }
        modelsRootDir.listFiles()?.filter { it.isDirectory && it.name.startsWith(".backup_") }
            ?.map { it.name.removePrefix(".backup_") }?.filter(::isValidModelId)
            ?.forEach { recover(modelsRootDir, it) }
        val result = mutableListOf<InstalledModel>()
        val coveredIds = mutableSetOf<String>()

        modelsRootDir.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") && isValidModelId(it.name) }
            ?.sortedBy { it.name }
            ?.forEach { subDir ->
                if (hasCompleteModelDir(subDir)) {
                    val meta = readBundleMeta(subDir)
                    val languages = meta?.languages
                        ?.map { it.lowercase(Locale.ROOT).trim() }
                        ?.filter { it.isNotEmpty() }
                        ?.ifEmpty { inferLanguagesFromId(subDir.name) }
                        ?: inferLanguagesFromId(subDir.name)
                    val (hash, release) = receipt(subDir)
                    val files = subDir.listFiles()?.filter { it.isFile }.orEmpty()
                    val totalSize = files.sumOf { it.length() }
                    val lastMod = files.maxOfOrNull { it.lastModified() } ?: 0L
                    result.add(
                        InstalledModel(
                            id = subDir.name,
                            dir = subDir,
                            languages = languages,
                            sizeBytes = totalSize,
                            lastModifiedMillis = lastMod,
                            isLegacyFlat = false,
                            architecture = meta?.architecture ?: "llama-27m-int8",
                            license = meta?.license ?: "GPL-3.0-only",
                            sha256 = hash,
                            releaseNumber = release
                        )
                    )
                    coveredIds.add(subDir.name)
                }
            }

        // Backwards compatibility: flat Nightly-extracted or sideloaded model in models/plektra_lm/
        if ("de_en" !in coveredIds && !isLegacyDisabled(modelsRootDir) &&
            hasCompleteModelDir(modelsRootDir)
        ) {
            val meta = readBundleMeta(modelsRootDir)
            val languages = meta?.languages
                ?.map { it.lowercase(Locale.ROOT).trim() }
                ?.filter { it.isNotEmpty() }
                ?.ifEmpty { listOf("de", "en") }
                ?: listOf("de", "en")
            val flatFiles = modelsRootDir.listFiles()?.filter { it.isFile }.orEmpty()
            val flatSize = flatFiles.sumOf { it.length() }
            val flatLastMod = flatFiles.maxOfOrNull { it.lastModified() } ?: 0L
            result.add(
                InstalledModel(
                    id = "de_en",
                    dir = modelsRootDir,
                    languages = languages,
                    sizeBytes = flatSize,
                    lastModifiedMillis = flatLastMod,
                    isLegacyFlat = true,
                    architecture = meta?.architecture ?: "llama-27m-int8",
                    license = meta?.license ?: "GPL-3.0-only"
                )
            )
        }

        return result.sortedBy { it.id }
    }

    fun deleteModel(context: Context, modelId: String): Boolean {
        val deleted = deleteModel(modelsRootDir(context), modelId)
        if (deleted) {
            notifyModelsChanged(context)
        }
        return deleted
    }

    @Synchronized
    internal fun deleteModel(modelsRootDir: File, modelId: String): Boolean {
        if (!isValidModelId(modelId) || !modelsRootDir.isDirectory) return false
        if (!recover(modelsRootDir, modelId)) return false
        val rootCanonical = modelsRootDir.canonicalPath + File.separator
        val targetDir = File(modelsRootDir, modelId)
        val managed = targetDir.isDirectory && targetDir.canonicalPath.startsWith(rootCanonical)
        val legacy = modelId == "de_en" && hasCompleteModelDir(modelsRootDir)
        if (!managed && !legacy) return false
        if (legacy) {
            // Previous Nightlies extracted the pair directly in the root. A user may also
            // have sideloaded files there. Only reclaim the exact bundled pair.
            val disabled = File(modelsRootDir, LEGACY_DISABLED)
            try {
                if (!disabled.createNewFile() && !disabled.isFile) return false
            } catch (_: IOException) {
                return false
            }
            val weights = File(modelsRootDir, "R05a_27M_stateless_int8.onnx")
            val tokenizer = File(modelsRootDir, TOKENIZER_FILE_NAME)
            val bundled = runCatching {
                weights.isFile && modelsRootDir.listFiles { f -> f.name.endsWith(".onnx") }?.size == 1 &&
                    calculateSha256(weights) == "73c44ab802c4151608eefd5aa3da25909bdd4ac2c192074cc56b1ca4e42d9cf7" &&
                    calculateSha256(tokenizer) == "4c638b7d6e6b56d07d629112476e0920dd679a441c982827e23c3bb5b4efe4cf"
            }.getOrDefault(false)
            if (bundled && weights.delete()) tokenizer.delete()
        }
        return !managed || targetDir.deleteRecursively()
    }

    internal fun hasCompleteModelDir(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val tok = File(dir, TOKENIZER_FILE_NAME)
        if (!tok.isFile || tok.length() == 0L) return false
        val onnxFiles = dir.listFiles { file ->
            file.isFile && file.name.endsWith(".onnx") && file.length() > 0L
        }
        return !onnxFiles.isNullOrEmpty()
    }

    private fun readBundleMeta(dir: File): ModelBundleMeta? {
        val metaFile = File(dir, MODEL_META_FILE_NAME)
        if (!metaFile.isFile) return null
        return runCatching {
            manifestJson.decodeFromString<ModelBundleMeta>(metaFile.readText())
        }.getOrNull()
    }

    private fun inferLanguagesFromId(modelId: String): List<String> =
        modelId.split('_').filter { it.length == 2 && it.all { c -> c in 'a'..'z' } }

    internal fun calculateSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
