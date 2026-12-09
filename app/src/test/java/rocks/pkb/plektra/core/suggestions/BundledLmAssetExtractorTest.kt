package rocks.pkb.plektra.core.suggestions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

class BundledLmAssetExtractorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeAssetSource(
        private val files: Map<String, ByteArray>,
        private val failOnPath: String? = null
    ) : BundledLmAssetExtractor.AssetSource {
        override fun list(path: String): Array<String>? {
            val prefix = "$path/"
            val matching = files.keys
                .filter { it.startsWith(prefix) }
                .map { it.removePrefix(prefix) }
                .filter { !it.contains("/") }
            return if (matching.isEmpty()) emptyArray() else matching.toTypedArray()
        }

        override fun open(path: String): InputStream {
            if (path == failOnPath) {
                throw IOException("Simulated asset read failure for $path")
            }
            val bytes = files[path] ?: throw IOException("Missing asset $path")
            return ByteArrayInputStream(bytes)
        }
    }

    @Test
    fun extractsBundledOnnxAndTokenizerWhenTargetEmpty() {
        val target = File(tempFolder.root, "models/plektra_lm")
        val assets = FakeAssetSource(
            mapOf(
                "models/plektra_lm/tokenizer.json" to "{\"version\":\"1.0\"}".toByteArray(),
                "models/plektra_lm/R05a_27M_stateless_int8.onnx" to byteArrayOf(1, 2, 3, 4),
                "models/plektra_lm/README.txt" to "ignored".toByteArray()
            )
        )

        val ok = BundledLmAssetExtractor.extractIfMissing(assets, target)

        assertTrue(ok)
        assertTrue(File(target, "tokenizer.json").isFile)
        assertTrue(File(target, "R05a_27M_stateless_int8.onnx").isFile)
        assertFalse(File(target, "README.txt").exists())
    }

    @Test
    fun preservesExistingSideloadedModelWithoutOverwriting() {
        val target = File(tempFolder.root, "models/plektra_lm").apply { mkdirs() }
        val customTok = File(target, "tokenizer.json").apply { writeText("custom-tok") }
        val customOnnx = File(target, "custom_personal_stateless_int8.onnx").apply { writeBytes(byteArrayOf(9, 9)) }

        val assets = FakeAssetSource(
            mapOf(
                "models/plektra_lm/tokenizer.json" to "bundled-tok".toByteArray(),
                "models/plektra_lm/R05a_27M_stateless_int8.onnx" to byteArrayOf(1, 2, 3)
            )
        )

        val ok = BundledLmAssetExtractor.extractIfMissing(assets, target)

        assertTrue(ok)
        assertEquals("custom-tok", customTok.readText())
        assertTrue(customOnnx.isFile)
        assertFalse(File(target, "R05a_27M_stateless_int8.onnx").exists())
    }

    @Test
    fun returnsFalseCleanlyWhenNoBundledAssetsExist() {
        val target = File(tempFolder.root, "models/plektra_lm")
        val assets = FakeAssetSource(emptyMap())

        val ok = BundledLmAssetExtractor.extractIfMissing(assets, target)

        assertFalse(ok)
        assertFalse(target.exists())
    }

    @Test
    fun cleansUpTempFilesOnFailure() {
        val target = File(tempFolder.root, "models/plektra_lm")
        val assets = FakeAssetSource(
            files = mapOf(
                "models/plektra_lm/tokenizer.json" to "{\"ok\":true}".toByteArray(),
                "models/plektra_lm/R05a_27M_stateless_int8.onnx" to byteArrayOf(1, 2, 3)
            ),
            failOnPath = "models/plektra_lm/R05a_27M_stateless_int8.onnx"
        )

        val ok = BundledLmAssetExtractor.extractIfMissing(assets, target)

        assertFalse(ok)
        val leftover = target.listFiles()?.map { it.name }.orEmpty()
        assertTrue("Expected no leftover files, found $leftover", leftover.isEmpty())
    }
}
