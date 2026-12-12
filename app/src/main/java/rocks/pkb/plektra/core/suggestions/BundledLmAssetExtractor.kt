package rocks.pkb.plektra.core.suggestions

import android.content.res.AssetManager
import rocks.pkb.plektra.dictionaries.ModelRepositoryManager
import java.io.File
import java.io.InputStream

/**
 * Extracts a bundled ONNX language model from APK assets (`assets/models/plektra_lm/`)
 * into the app's private `files/models/plektra_lm/` directory on first use.
 *
 * Guarantees:
 * - Never overwrites an already-present sideloaded or previously extracted model
 *   (`tokenizer.json` + at least one non-empty `*.onnx` file in [targetDir]).
 * - Atomic per-file writes (`<name>.tmp` -> rename) so interrupted extractions never
 *   leave corrupt model files behind.
 * - Clean no-op (`false`) when no bundled model assets are present (e.g. Stable / F-Droid / CI).
 */
object BundledLmAssetExtractor {

    const val DEFAULT_ASSET_DIR = "models/plektra_lm"
    private const val TOKENIZER_FILE_NAME = "tokenizer.json"

    interface AssetSource {
        fun list(path: String): Array<String>?
        fun open(path: String): InputStream
    }

    private class AndroidAssetSource(private val assets: AssetManager) : AssetSource {
        override fun list(path: String): Array<String>? = assets.list(path)
        override fun open(path: String): InputStream = assets.open(path)
    }

    private val extractLock = Any()

    fun extractIfMissing(
        assets: AssetManager,
        targetDir: File,
        assetDir: String = DEFAULT_ASSET_DIR
    ): Boolean = extractIfMissing(AndroidAssetSource(assets), targetDir, assetDir)

    internal fun extractIfMissing(
        assetSource: AssetSource,
        targetDir: File,
        assetDir: String = DEFAULT_ASSET_DIR
    ): Boolean = synchronized(extractLock) {
        if (ModelRepositoryManager.isLegacyDisabled(targetDir)) return false
        if (hasCompleteModel(targetDir)) {
            return true
        }

        val entries = try {
            assetSource.list(assetDir)?.toList().orEmpty()
        } catch (_: Exception) {
            return false
        }

        val requiredFiles = entries.filter { name ->
            name == TOKENIZER_FILE_NAME || name.endsWith(".onnx")
        }
        val hasTokenizer = requiredFiles.contains(TOKENIZER_FILE_NAME)
        val hasOnnx = requiredFiles.any { it.endsWith(".onnx") }
        if (!hasTokenizer || !hasOnnx) {
            return false
        }

        if (!targetDir.exists() && !targetDir.mkdirs()) {
            return false
        }

        val stagedFiles = mutableListOf<Pair<File, File>>()
        try {
            for (name in requiredFiles) {
                val dest = File(targetDir, name)
                if (dest.isFile && dest.length() > 0L) {
                    continue
                }
                val tmp = File(targetDir, "$name.tmp")
                assetSource.open("$assetDir/$name").use { input ->
                    tmp.outputStream().use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
                if (!tmp.isFile || tmp.length() == 0L) {
                    tmp.delete()
                    return false
                }
                stagedFiles.add(tmp to dest)
            }
            for ((tmp, dest) in stagedFiles) {
                if (dest.exists()) {
                    dest.delete()
                }
                if (!tmp.renameTo(dest)) {
                    return false
                }
            }
        } catch (_: Exception) {
            for ((tmp, _) in stagedFiles) {
                tmp.delete()
            }
            targetDir.listFiles { _, name -> name.endsWith(".tmp") }?.forEach { it.delete() }
            return false
        }

        return hasCompleteModel(targetDir)
    }

    internal fun hasCompleteModel(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val tok = File(dir, TOKENIZER_FILE_NAME)
        if (!tok.isFile || tok.length() == 0L) return false
        val onnxFiles = dir.listFiles { file ->
            file.isFile && file.name.endsWith(".onnx") && file.length() > 0L
        }
        return !onnxFiles.isNullOrEmpty()
    }
}
