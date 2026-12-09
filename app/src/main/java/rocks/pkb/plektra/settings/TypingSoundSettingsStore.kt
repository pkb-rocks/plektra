package rocks.pkb.plektra.settings

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import rocks.pkb.plektra.SettingsManager
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipInputStream

/**
 * Owns typing sound mode/output preferences, custom pack ZIP extraction, size/path guards,
 * and audio file resolution.
 */
internal object TypingSoundSettingsStore {
    private const val TAG = "TypingSoundStore"

    fun getTypingSoundMode(context: Context): String {
        val mode = SettingsManager.getPreferences(context)
            .getString(SettingsManager.KEY_TYPING_SOUND_MODE, SettingsManager.DEFAULT_TYPING_SOUND_MODE)
        return when (mode) {
            SettingsManager.TYPING_SOUND_MODE_CLICK,
            SettingsManager.TYPING_SOUND_MODE_TYPEWRITER,
            SettingsManager.TYPING_SOUND_MODE_CUSTOM -> mode
            else -> SettingsManager.TYPING_SOUND_MODE_OFF
        }
    }

    fun setTypingSoundMode(context: Context, mode: String) {
        val normalized = when (mode) {
            SettingsManager.TYPING_SOUND_MODE_CLICK,
            SettingsManager.TYPING_SOUND_MODE_TYPEWRITER,
            SettingsManager.TYPING_SOUND_MODE_CUSTOM -> mode
            else -> SettingsManager.TYPING_SOUND_MODE_OFF
        }
        SettingsManager.getPreferences(context).edit()
            .putString(SettingsManager.KEY_TYPING_SOUND_MODE, normalized)
            .apply()
    }

    fun getTypingSoundOutputMode(context: Context): String {
        val mode = SettingsManager.getPreferences(context)
            .getString(SettingsManager.KEY_TYPING_SOUND_OUTPUT_MODE, SettingsManager.DEFAULT_TYPING_SOUND_OUTPUT_MODE)
        return when (mode) {
            SettingsManager.TYPING_SOUND_OUTPUT_SYSTEM,
            SettingsManager.TYPING_SOUND_OUTPUT_NOTIFICATION -> mode
            else -> SettingsManager.TYPING_SOUND_OUTPUT_MEDIA
        }
    }

    fun setTypingSoundOutputMode(context: Context, mode: String) {
        val normalized = when (mode) {
            SettingsManager.TYPING_SOUND_OUTPUT_SYSTEM,
            SettingsManager.TYPING_SOUND_OUTPUT_NOTIFICATION -> mode
            else -> SettingsManager.TYPING_SOUND_OUTPUT_MEDIA
        }
        SettingsManager.getPreferences(context).edit()
            .putString(SettingsManager.KEY_TYPING_SOUND_OUTPUT_MODE, normalized)
            .apply()
    }

    fun getTypingSoundCustomDisplayName(context: Context): String? =
        SettingsManager.getPreferences(context)
            .getString(SettingsManager.KEY_TYPING_SOUND_CUSTOM_DISPLAY_NAME, null)
            ?.takeIf { it.isNotBlank() }

    fun getTypingSoundCustomFile(context: Context): File? {
        val fileName = SettingsManager.getPreferences(context)
            .getString(SettingsManager.KEY_TYPING_SOUND_CUSTOM_FILE_NAME, null)
            ?.takeIf { it.isNotBlank() }
            ?: return null
        return File(File(context.filesDir, SettingsManager.TYPING_SOUND_CUSTOM_DIR), fileName).takeIf { it.isFile }
    }

    fun getTypingSoundCustomGroupFiles(context: Context): Map<String, List<File>> {
        val storedName = SettingsManager.getPreferences(context)
            .getString(SettingsManager.KEY_TYPING_SOUND_CUSTOM_FILE_NAME, null)
            ?.takeIf { it.isNotBlank() }
            ?: return emptyMap()
        val root = File(File(context.filesDir, SettingsManager.TYPING_SOUND_CUSTOM_DIR), storedName)
        if (!root.isDirectory) {
            getTypingSoundCustomFile(context)?.let { file ->
                return mapOf("normal" to listOf(file))
            }
            return emptyMap()
        }

        return SettingsManager.TYPING_SOUND_GROUPS.associateWith { group ->
            File(root, group)
                .listFiles()
                .orEmpty()
                .filter { it.isFile && it.extension.lowercase() in SettingsManager.TYPING_SOUND_AUDIO_EXTENSIONS }
                .sortedBy { it.name }
        }.filterValues { it.isNotEmpty() }
    }

    fun importTypingSoundPack(context: Context, uri: Uri): Boolean {
        val displayName = queryDisplayName(context, uri) ?: return false
        val extension = displayName.substringAfterLast('.', "").lowercase()
        if (extension != "zip") {
            return false
        }

        val targetDir = File(context.filesDir, SettingsManager.TYPING_SOUND_CUSTOM_DIR).apply { mkdirs() }
        val stagingDir = File(targetDir, "${SettingsManager.TYPING_SOUND_CUSTOM_PACK_DIR}_staging").apply {
            deleteRecursively()
            mkdirs()
        }
        val finalDir = File(targetDir, SettingsManager.TYPING_SOUND_CUSTOM_PACK_DIR)

        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                extractTypingSoundPack(input, stagingDir)
            } ?: return false

            if (File(stagingDir, "normal").listFiles().orEmpty().none { it.isFile }) {
                stagingDir.deleteRecursively()
                return false
            }

            finalDir.deleteRecursively()
            if (!stagingDir.renameTo(finalDir)) {
                stagingDir.copyRecursively(finalDir, overwrite = true)
                stagingDir.deleteRecursively()
            }

            SettingsManager.getPreferences(context).edit()
                .putString(SettingsManager.KEY_TYPING_SOUND_CUSTOM_FILE_NAME, finalDir.name)
                .putString(SettingsManager.KEY_TYPING_SOUND_CUSTOM_DISPLAY_NAME, displayName)
                .putString(SettingsManager.KEY_TYPING_SOUND_MODE, SettingsManager.TYPING_SOUND_MODE_CUSTOM)
                .putLong(SettingsManager.KEY_TYPING_SOUND_UPDATED_AT, System.currentTimeMillis())
                .apply()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error importing typing sound", e)
            stagingDir.deleteRecursively()
            false
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex != -1 && cursor.moveToFirst()) {
                    return cursor.getString(nameIndex)
                }
            }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    }

    private fun extractTypingSoundPack(input: InputStream, targetDir: File) {
        var fileCount = 0
        var totalBytes = 0L
        ZipInputStream(input.buffered()).use { zip ->
            var entry = zip.nextEntry
            val canonicalTargetRoot = targetDir.canonicalFile

            while (entry != null) {
                val entryName = entry.name.removePrefix("./")
                if (!entry.isDirectory && !entryName.startsWith("__MACOSX/")) {
                    val group = resolveTypingSoundGroup(entryName)
                    val extension = entryName.substringAfterLast('.', "").lowercase()
                    if (group != null && extension in SettingsManager.TYPING_SOUND_AUDIO_EXTENSIONS) {
                        fileCount += 1
                        if (fileCount > SettingsManager.TYPING_SOUND_MAX_PACK_FILES) {
                            throw IllegalArgumentException("Typing sound pack has too many files")
                        }

                        val outFile = File(
                            File(targetDir, group).apply { mkdirs() },
                            "${fileCount.toString().padStart(3, '0')}.$extension"
                        )
                        val canonicalOutFile = outFile.canonicalFile
                        if (!canonicalOutFile.path.startsWith(canonicalTargetRoot.path)) {
                            throw IllegalStateException("Refusing to unzip entry outside target dir: $entryName")
                        }

                        canonicalOutFile.outputStream().use { output ->
                            totalBytes += copyWithLimit(
                                zip,
                                output,
                                SettingsManager.TYPING_SOUND_MAX_FILE_BYTES,
                                SettingsManager.TYPING_SOUND_MAX_PACK_BYTES - totalBytes
                            )
                        }
                    }
                }

                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
    }

    private fun resolveTypingSoundGroup(entryName: String): String? {
        val parts = entryName.split('/').filter { it.isNotBlank() }
        return parts.firstOrNull { it.lowercase() in SettingsManager.TYPING_SOUND_GROUPS }?.lowercase()
    }

    private fun copyWithLimit(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long,
        remainingPackBytes: Long = Long.MAX_VALUE
    ): Long {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var copied = 0L
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            copied += read
            if (copied > maxBytes || copied > remainingPackBytes) {
                throw IllegalArgumentException("Typing sound import exceeds size limits")
            }
            output.write(buffer, 0, read)
        }
        return copied
    }
}
