package rocks.pkb.plektra.core.suggestions

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import rocks.pkb.plektra.dictionaries.ModelDownloadResult
import rocks.pkb.plektra.dictionaries.ModelRepositoryManager
import java.io.File
import java.util.Locale
import kotlin.system.measureNanoTime

internal fun germanLmReferenceDir(): File? =
    listOf(File("build"), File("../build")).map { File(it, "qa/lm/models/plektra_lm") }
        .firstOrNull { File(it, "R05a_27M_stateless_int8.onnx").isFile && File(it, "tokenizer.json").isFile }

class OnnxBundleContractTest {
    @get:Rule val temp = TemporaryFolder()

    private val cases = mapOf(
        "de" to ("Ich gehe nach" to "Hause"),
        "fr" to ("Je ne sais" to "pas"),
        "es" to ("No lo" to "sé"),
        "it" to ("Non lo" to "so"),
        "nl" to ("Ik weet het" to "niet"),
        "pl" to ("Nie wiem" to "co"),
        "pt" to ("Eu não" to "sei"),
        "ru" to ("Я не" to "могу")
    )
    private val singles = cases + mapOf(
        "en" to ("I don't know what to" to "do"),
        "fr" to ("Merci beaucoup pour votre" to "aide"),
        "es" to ("El tren sale a las" to "diez")
    )
    private val expectedIds = singles.keys + cases.keys.map { "${it}_en" }
    private val policy = MultiWordSlotPolicy(enabled = false)

    private fun bundledCatalog(): rocks.pkb.plektra.dictionaries.ModelManifest {
        val catalog = listOf(File("src/main"), File("app/src/main")).map {
            File(it, "assets/common/model_catalog.json")
        }.single { it.isFile }
        return ModelRepositoryManager.parseManifest(catalog.readText())
    }

    @Test
    fun offlineCatalogCoversEachSupportedPairWithDistinctVerifiedReleaseAssets() {
        val catalog = bundledCatalog()
        assertEquals("v4", catalog.releaseTag)
        assertEquals(expectedIds, catalog.items.map { it.id }.toSet())
        assertEquals(expectedIds.size, catalog.items.size)
        assertEquals(expectedIds.size, catalog.items.map { it.sha256 }.toSet().size)
        for (item in catalog.items) {
            assertEquals(item.id.split('_'), item.languages)
            assertEquals(item.id, if (item.languages.size == 1) 4 else 3, ModelRepositoryManager.releaseNumber(item.url))
            assertTrue(item.id, item.name.isNotBlank())
        }
    }

    @Test
    fun installAllBundlesAndExerciseRealPredictionsCorrectionsAndEviction() {
        val path = System.getenv("PLEKTRA_LM_BUNDLES_DIR")
        assumeTrue("Set PLEKTRA_LM_BUNDLES_DIR to run external model contracts", !path.isNullOrBlank())
        val root = temp.newFolder("models")
        val manifest = bundledCatalog()
        val items = manifest.items.associateBy { it.id }
        assertEquals(expectedIds, items.keys)
        for ((id, item) in items) {
            val zip = File(path, item.filename)
            val checksum = File(path, "${zip.name}.sha256").readText().trim().substringBefore(' ')
            assertEquals(id, item.bytes, zip.length())
            assertEquals(id, item.sha256, checksum)
            assertTrue(id, checkNotNull(ModelRepositoryManager.releaseNumber(item.url)) >= 3)
            val result = ModelRepositoryManager.installModelZip(zip, root, id, checksum)
            assertEquals(id, ModelDownloadResult.Success(id), result)
            val tokenizerFile = File(root, "$id/tokenizer.json")
            val tokenizer = ByteLevelBpeTokenizer.fromFile(tokenizerFile)
            val vocab = Json.parseToJsonElement(tokenizerFile.readText()).jsonObject
                .getValue("model").jsonObject.getValue("vocab").jsonObject
            fun token(name: String) = (vocab["<|$name|>"] ?: vocab.getValue("<$name>")).jsonPrimitive.int
            assertEquals(id, token("eos"), tokenizer.eosTokenId)
            assertEquals(id, token("pad"), tokenizer.padTokenId)
            assertEquals(id, token("unk"), tokenizer.unkTokenId)
            assertEquals(id, 3, setOf(token("eos"), token("pad"), token("unk")).size)
        }

        val german = ByteLevelBpeTokenizer.fromFile(File(root, "de_en/tokenizer.json"))
        val mixedContext = "Das Meeting was really"
        assertEquals("Das meeting was really", OnnxLmReranker.englishPredictionContext(mixedContext, german))
        val unchanged = "Meeting requests for API clients in New York"
        assertEquals(unchanged, OnnxLmReranker.englishPredictionContext(unchanged, german))

        val frDir = File(root, "fr_en")
        val tokenizerFile = File(frDir, "tokenizer.json")
        val tokenizer = ByteLevelBpeTokenizer.fromFile(tokenizerFile)
        val probe = "été à Paris"
        assertEquals(probe, tokenizer.decode(tokenizer.encode(probe)))
        val altered = temp.newFile("mismatched-vocabulary.json")
        val json = Json.parseToJsonElement(tokenizerFile.readText()).jsonObject
        val extra = Json.parseToJsonElement("""{"content":"<test>","id":${tokenizer.vocabSize}}""")
        val added = JsonArray(json.getValue("added_tokens").jsonArray + extra)
        altered.writeText(JsonObject(json + ("added_tokens" to added)).toString())
        assertEquals(tokenizer.vocabSize + 1, ByteLevelBpeTokenizer.fromFile(altered).vocabSize)
        OnnxLmReranker(OnnxLmConfig(frDir, tokenizerFile = altered)).use {
            assertFalse("Tokenizer larger than logits must be rejected", it.load())
        }

        MultiLanguageOnnxLmReranker(root).use { router ->
            assertEquals(expectedIds, router.refreshCatalog().map { it.id }.toSet())
            for ((language, sample) in singles) {
                val locale = Locale.forLanguageTag(language)
                val session = AnalysisSessionContext("qa", locale, emptyList(), sample.first)
                assertEquals(listOf(language), router.modelsForInputStyle(listOf(locale)))
                assertTrue(language, router.loadForLocale(locale))
                assertEquals(language, router.loadedModelIds().last())
                assertTrue(router.loadedModelIds().size <= 2)
                val top = router.predictNextWords(session, 3, policy, 1000).map { it.candidate }
                assertTrue("$language target missing in $top", sample.second in top)
                val correction = cases[language] ?: sample
                val candidates = listOf("xqzx", correction.second).map {
                    WordCorrectionCandidate(it, 1, 1.0, 0.6, CandidateOrigin.FULL_SYMSPELL)
                }
                val ranked = router.rerankCandidates(
                    session.copy(precedingText = correction.first), correction.second + "x", candidates, 1000
                )
                assertEquals(language, CandidateOrigin.LM_RERANKED, ranked.first().origin)
                assertEquals(language, correction.second, ranked.first().word)
            }
            for ((language, sample) in cases) {
                val locale = Locale.forLanguageTag(language)
                val session = AnalysisSessionContext("qa", locale, listOf(Locale.ENGLISH), sample.first)
                val pair = listOf(locale, Locale.ENGLISH)
                assertEquals(listOf("${language}_en"), router.modelsForInputStyle(pair))
                val loadNs = measureNanoTime { assertTrue(language, router.loadForLocale(locale, listOf(Locale.ENGLISH))) }
                assertTrue(router.loadedModelIds().size <= 2)
                val top = router.predictNextWords(session, 3, policy, 1000).map { it.candidate }
                assertTrue("$language target missing in $top", sample.second in top)
                val english = session.copy(
                    locale = Locale.ENGLISH, extraLocales = listOf(locale), precedingText = "I don't know what to"
                )
                assertTrue(router.predictNextWords(english, 3, policy, 1000).any { it.candidate == "do" })
                assertEquals("${language}_en", router.loadedModelIds().last())

                val candidates = listOf("xqzx", sample.second).map {
                    WordCorrectionCandidate(it, 1, 1.0, 0.6, CandidateOrigin.FULL_SYMSPELL)
                }
                val ranked = router.rerankCandidates(session, sample.second + "x", candidates, 1000)
                assertEquals(language, CandidateOrigin.LM_RERANKED, ranked.first().origin)
                assertEquals(language, sample.second, ranked.first().word)
                assertEquals(candidates, router.rerankCandidates(session, "x", candidates, 1))
                assertTrue(router.predictNextWords(session, 3, policy, 1).isEmpty())

                val timings = List(20) {
                    measureNanoTime {
                        assertTrue(router.predictNextWords(session, 3, policy, 1000).isNotEmpty())
                    } / 1_000_000.0
                }.sorted()
                val rss = File("/proc/self/status").takeIf { it.isFile }?.useLines { lines ->
                    lines.firstOrNull { it.startsWith("VmRSS:") }
                }
                println("ONNX $language loadMs=${loadNs / 1e6} p50Ms=${timings[9]} p95Ms=${timings[18]} " +
                    "within65ms=${timings.count { it <= 65.0 }}/20 $rss ${router.diagnostics()}")
            }
            assertTrue(router.predictNextWords(AnalysisSessionContext("qa", Locale.JAPANESE), 3, policy, 100).isEmpty())
            for ((locale, text) in listOf(Locale.GERMAN to "Das Meeting was really", Locale.FRENCH to "Le meeting was really")) {
                assertTrue(router.loadForLocale(locale, listOf(Locale.ENGLISH)))
                val mixed = AnalysisSessionContext("mix", Locale.ENGLISH, listOf(locale), text)
                assertTrue(router.predictNextWords(mixed, 3, policy, 1000).any { it.candidate == "good" })
            }
        }
        // Recreate the router from disk. A surviving English pair must not silently
        // supply predictions in a German-only style after its single model is removed.
        MultiLanguageOnnxLmReranker(root).use { router ->
            val german = AnalysisSessionContext("qa", Locale.GERMAN, emptyList(), "Ich gehe nach")
            assertTrue(router.loadForLocale(Locale.GERMAN))
            assertEquals(listOf("de", "fr"), router.modelsForInputStyle(listOf(Locale.GERMAN, Locale.FRENCH)))
            assertTrue(router.predictNextWords(german, 3, policy, 1000).any { it.candidate == "Hause" })
            assertTrue(ModelRepositoryManager.deleteModel(root, "de"))
            assertEquals(expectedIds - "de", router.refreshCatalog().map { it.id }.toSet())
            assertFalse(router.loadForLocale(Locale.GERMAN))
            assertTrue(router.predictNextWords(german, 3, policy, 1000).isEmpty())
            assertTrue(router.loadForLocale(Locale.GERMAN, listOf(Locale.ENGLISH)))
            assertEquals(listOf("de_en"), router.loadedModelIds().toList())
        }
    }
}
