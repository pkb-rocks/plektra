package rocks.pkb.plektra.dictionaries

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ModelRepositoryManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createZip(name: String, entries: Map<String, ByteArray>): File {
        val zipFile = File(tempFolder.root, name)
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            for ((entryName, bytes) in entries) {
                zos.putNextEntry(ZipEntry(entryName))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return zipFile
    }

    @Test
    fun parseManifest_handlesAllFieldsAndUnknownKeys() {
        val raw = """
            {
              "schemaVersion": 1,
              "generatedAt": "2026-12-10T01:00:00Z",
              "releaseTag": "v2",
              "items": [
                {
                  "id": "fr_en",
                  "filename": "plektra_lm_fr_en.zip",
                  "url": "https://github.com/pkb-rocks/plektra-dict/releases/download/v2/plektra_lm_fr_en.zip",
                  "bytes": 24000000,
                  "sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                  "updatedAt": "2026-12-10T01:00:00Z",
                  "name": "French + English (27M INT8)",
                  "shortDescription": "On-device neural reranking • GPLv3",
                  "languageTag": "fr-FR",
                  "languages": ["fr", "en"],
                  "architecture": "llama-27m-int8",
                  "license": "GPL-3.0-only",
                  "upstreamCorpus": "Tatoeba (CC BY 2.0 FR)",
                  "futureExtraField": true
                }
              ]
            }
        """.trimIndent()

        val manifest = ModelRepositoryManager.parseManifest(raw)
        assertEquals(1, manifest.schemaVersion)
        assertEquals("v2", manifest.releaseTag)
        assertEquals(1, manifest.items.size)
        val item = manifest.items.first()
        assertEquals("fr_en", item.id)
        assertEquals(listOf("fr", "en"), item.languages)
        assertEquals("GPL-3.0-only", item.license)
        for (invalid in listOf(
            raw.replace("github.com", "example.org"),
            raw.replace("24000000", "0"),
            raw.replace("fr_en.zip", "nl_en.zip"),
            raw.replace("schemaVersion\": 1", "schemaVersion\": 2"),
            raw.replace("\"fr\", \"en\"", "\"it\", \"en\"")
        )) {
            assertTrue(runCatching { ModelRepositoryManager.parseManifest(invalid) }.isFailure)
        }
    }

    private val validMinimalTokenizerJson = """
        {
          "version": "1.0",
          "model": {
            "type": "BPE",
            "vocab": {"<|eos|>": 0, "<|pad|>": 1, "<|unk|>": 2, "a": 3},
            "merges": []
          },
          "added_tokens": []
        }
    """.trimIndent().toByteArray()

    private fun testBundle(name: String, id: String = "it_en", weights: String = "weights"): File {
        fun digest(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
        val metadata = """
            {
                "schemaVersion": 1,
                "id": "$id",
                "languages": ["${id.substringBefore('_')}", "en"],
                "onnxSha256": "${digest(weights.toByteArray())}",
                "tokenizerSha256": "${digest(validMinimalTokenizerJson)}"
            }
        """.trimIndent()
        return createZip(
            name,
            mapOf(
                "tokenizer.json" to validMinimalTokenizerJson,
                "model_stateless_int8.onnx" to weights.toByteArray(),
                "model_meta.json" to metadata.toByteArray()
            )
        )
    }

    @Test
    fun installListAndDeleteValidModelZip() {
        val modelsRoot = tempFolder.newFolder("models_root")
        val zipFile = testBundle("plektra_lm_it_en.zip")
        val sha = ModelRepositoryManager.calculateSha256(zipFile)

        val result = ModelRepositoryManager.installModelZip(
            zipFile = zipFile,
            modelsRootDir = modelsRoot,
            modelId = "it_en",
            expectedSha256 = sha,
            releaseNumber = 3,
            validateModel = { File(it, "model_stateless_int8.onnx").readText() == "weights" }
        )
        assertEquals(ModelDownloadResult.Success("it_en"), result)

        val installed = ModelRepositoryManager.listInstalledModels(modelsRoot)
        assertEquals(1, installed.size)
        assertEquals("it_en", installed[0].id)
        assertEquals(sha, installed[0].sha256)
        assertEquals(3, installed[0].releaseNumber)
        assertEquals(listOf("it", "en"), installed[0].languages)
        assertFalse(installed[0].isLegacyFlat)

        assertTrue(ModelRepositoryManager.deleteModel(modelsRoot, "it_en"))
        assertTrue(ModelRepositoryManager.listInstalledModels(modelsRoot).isEmpty())
    }

    @Test
    fun badOrOlderUpdatesNeverReplaceWorkingBundle() {
        val dir = tempFolder.newFolder("models_update")
        fun install(file: File, release: Int, valid: Boolean = true) =
            ModelRepositoryManager.installModelZip(
                file, dir, "it_en", ModelRepositoryManager.calculateSha256(file),
                releaseNumber = release, validateModel = { valid }
            )
        val original = testBundle("v3.zip")
        val zip = testBundle("v4.zip", weights = "new")
        assertEquals(ModelDownloadResult.Success("it_en"), install(original, 3))
        assertEquals(ModelDownloadResult.InvalidFormat, install(testBundle("wrong.zip", "de_en"), 4))
        assertEquals(ModelDownloadResult.InvalidFormat, install(zip, 4, valid = false))
        assertEquals(ModelDownloadResult.InvalidFormat, install(zip, 2))
        assertEquals("weights", File(dir, "it_en/model_stateless_int8.onnx").readText())
        assertEquals(listOf("it_en"), dir.listFiles()!!.map { it.name })

        // Process death between the two directory renames.
        assertTrue(File(dir, "it_en").renameTo(File(dir, ".backup_it_en")))
        assertEquals(ModelRepositoryManager.calculateSha256(original),
            ModelRepositoryManager.listInstalledModels(dir).single().sha256)
        assertEquals(ModelDownloadResult.Success("it_en"), install(zip, 4))
        assertEquals("new", File(dir, "it_en/model_stateless_int8.onnx").readText())
        assertEquals(4, ModelRepositoryManager.listInstalledModels(dir).single().releaseNumber)
    }

    @Test
    fun realProbeRejectsNonModelEvenWithMatchingHashes() {
        val dir = tempFolder.newFolder("model_probe")
        val zip = testBundle("unloadable.zip")
        val result = ModelRepositoryManager.installModelZip(
            zip, dir, "it_en", ModelRepositoryManager.calculateSha256(zip)
        )
        assertEquals(ModelDownloadResult.InvalidFormat, result)
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun interruptedValidationDoesNotPublishStagingFiles() {
        val dir = tempFolder.newFolder("model_cancel")
        val zip = testBundle("interrupted.zip")
        var canceled = false
        try {
            ModelRepositoryManager.installModelZip(
                zip, dir, "it_en", ModelRepositoryManager.calculateSha256(zip),
                validateModel = { canceled = true; true },
                checkActive = { if (canceled) throw kotlinx.coroutines.CancellationException("test") }
            )
            org.junit.Assert.fail("Expected cancellation")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertTrue(canceled)
            assertTrue(dir.listFiles()!!.isEmpty())
        }
    }

    @Test
    fun installModelZip_rejectsCorruptTokenizerAndEnforcesHttpsUrl() {
        val modelsRoot = tempFolder.newFolder("models_corrupt_tok")
        val corruptZip = createZip(
            "corrupt_tok.zip",
            mapOf(
                "tokenizer.json" to """{"model":{"vocab":{"evil":999999999},"merges":[]}}""".toByteArray(),
                "model_stateless_int8.onnx" to "weights".toByteArray()
            )
        )
        val sha = ModelRepositoryManager.calculateSha256(corruptZip)
        val result = ModelRepositoryManager.installModelZip(corruptZip, modelsRoot, "de_en", sha)
        assertEquals(ModelDownloadResult.InvalidFormat, result)
        assertTrue(ModelRepositoryManager.listInstalledModels(modelsRoot).isEmpty())

        assertTrue(ModelRepositoryManager.isAllowedDownloadUrl("https://pkb.rocks/plektra-dict/models-manifest.json"))
        assertFalse(ModelRepositoryManager.isAllowedDownloadUrl("http://pkb.rocks/plektra-dict/models-manifest.json"))
    }

    @Test
    fun installModelZip_rejectsHashMismatch() {
        val modelsRoot = tempFolder.newFolder("models_hash")
        val zipFile = createZip(
            "bad_hash.zip",
            mapOf(
                "tokenizer.json" to "{}".toByteArray(),
                "model_stateless_int8.onnx" to "weights".toByteArray()
            )
        )
        val wrongSha = "0".repeat(64)

        val result = ModelRepositoryManager.installModelZip(zipFile, modelsRoot, "fr_en", wrongSha)
        assertEquals(ModelDownloadResult.HashMismatch, result)
        assertTrue(ModelRepositoryManager.listInstalledModels(modelsRoot).isEmpty())
    }

    @Test
    fun installModelZip_rejectsZipSlipTraversalAndSubdirectories() {
        val modelsRoot = tempFolder.newFolder("models_zipslip")
        val evilZip = createZip(
            "evil.zip",
            mapOf(
                "../escape.txt" to "pwned".toByteArray(),
                "tokenizer.json" to "{}".toByteArray(),
                "model_stateless_int8.onnx" to "weights".toByteArray()
            )
        )
        val sha = ModelRepositoryManager.calculateSha256(evilZip)

        val result = ModelRepositoryManager.installModelZip(evilZip, modelsRoot, "es_en", sha)
        assertEquals(ModelDownloadResult.InvalidFormat, result)
        assertFalse(File(modelsRoot.parentFile, "escape.txt").exists())
        assertTrue(ModelRepositoryManager.listInstalledModels(modelsRoot).isEmpty())
    }

    @Test
    fun installModelZip_rejectsIncompleteBundleMissingOnnx() {
        val modelsRoot = tempFolder.newFolder("models_incomplete")
        val incompleteZip = createZip(
            "incomplete.zip",
            mapOf("tokenizer.json" to "{}".toByteArray())
        )
        val sha = ModelRepositoryManager.calculateSha256(incompleteZip)

        val result = ModelRepositoryManager.installModelZip(incompleteZip, modelsRoot, "pl_en", sha)
        assertEquals(ModelDownloadResult.InvalidFormat, result)
    }

    @Test
    fun listInstalledModels_supportsLegacyFlatAndSubdirectoryPrecedence() {
        val modelsRoot = tempFolder.newFolder("models_legacy")
        File(modelsRoot, "tokenizer.json").writeText("{}")
        File(modelsRoot, "R05a_27M_stateless_int8.onnx").writeBytes("legacy".toByteArray())

        val legacyList = ModelRepositoryManager.listInstalledModels(modelsRoot)
        assertEquals(1, legacyList.size)
        assertEquals("de_en", legacyList[0].id)
        assertTrue(legacyList[0].isLegacyFlat)
        assertEquals(listOf("de", "en"), legacyList[0].languages)

        // Installing a proper de_en subdirectory supersedes the legacy flat entry
        val sub = File(modelsRoot, "de_en").apply { mkdirs() }
        File(sub, "tokenizer.json").writeText("{}")
        File(sub, "model_stateless_int8.onnx").writeBytes("new-bundle".toByteArray())

        val updatedList = ModelRepositoryManager.listInstalledModels(modelsRoot)
        assertEquals(1, updatedList.size)
        assertEquals("de_en", updatedList[0].id)
        assertFalse(updatedList[0].isLegacyFlat)
        assertTrue(ModelRepositoryManager.deleteModel(modelsRoot, "de_en"))
        assertTrue(ModelRepositoryManager.listInstalledModels(File(modelsRoot.path)).isEmpty())
        assertTrue(ModelRepositoryManager.isLegacyDisabled(modelsRoot))
        assertEquals("legacy", File(modelsRoot, "R05a_27M_stateless_int8.onnx").readText())

        val update = testBundle("download.zip", id = "de_en")
        assertEquals(ModelDownloadResult.Success("de_en"), ModelRepositoryManager.installModelZip(
            update, modelsRoot, "de_en", ModelRepositoryManager.calculateSha256(update),
            validateModel = { true }, releaseNumber = 3
        ))
        assertEquals(3, ModelRepositoryManager.listInstalledModels(modelsRoot).single().releaseNumber)
        assertTrue(ModelRepositoryManager.deleteModel(modelsRoot, "de_en"))
        assertTrue(ModelRepositoryManager.listInstalledModels(modelsRoot).isEmpty())
    }

    @Test
    fun rescanReclaimsAbandonedStagingButLeavesAnActiveValidationAlone() {
        val root = tempFolder.newFolder("rescan")
        val stale = File(root, ".staging_it_en_-153").apply { mkdirs() }
        File(stale, "weights").writeText("incomplete")
        val other = File(root, ".staging_unrelated").apply { mkdirs() }
        val zip = testBundle("valid.zip")
        val result = ModelRepositoryManager.installModelZip(
            zip, root, "it_en", ModelRepositoryManager.calculateSha256(zip),
            validateModel = { active ->
                assertTrue(ModelRepositoryManager.listInstalledModels(root).isEmpty())
                assertFalse(stale.exists())
                assertTrue(other.exists())
                ModelRepositoryManager.hasCompleteModelDir(active)
            }
        )
        assertEquals(ModelDownloadResult.Success("it_en"), result)
        assertTrue(other.exists())
    }
}
