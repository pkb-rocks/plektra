package rocks.pkb.plektra.dictionaries

import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.io.File
import java.io.InputStream

/** Stage and validate before replacing a working file. Validation retains only
 * relevant personal-word keys, never a full expanded dictionary index.
 * [onReplaced] runs synchronously right after the replacement, without a
 * cancellation checkpoint in between, so the IME learns about every swap.
 */
internal object DictionaryFileInstaller {
    // All imports and catalog transfers publish from the app's single process.
    // Keep only the final check and atomic rename under this lock. Android may
    // forbid hard links even between files in the same private directory.
    @Synchronized
    internal fun publish(staged: File, target: File, replace: Boolean): Boolean {
        if (!replace && target.isFile) return false
        Files.move(staged.toPath(), target.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return true
    }

    fun install(input: InputStream, target: File, personalKeys: Set<String>,
        checkpoint: () -> Unit = {}, onReplaced: () -> Unit = {}): Set<String> {
        val staged = File.createTempFile("dictionary-import-", ".tmp", target.parentFile)
        try {
            FileOutputStream(staged).use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    checkpoint()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
                output.fd.sync()
            }
            val found = staged.inputStream().use { StreamingDictionaryValidator.validate(it, personalKeys, checkpoint = checkpoint) }
            checkpoint()
            publish(staged, target, replace = true)
            onReplaced()
            return found
        } finally {
            staged.delete()
        }
    }
}
