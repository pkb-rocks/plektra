package rocks.pkb.plektra.core.suggestions

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-Kotlin ByteLevel BPE tokenizer compatible with HuggingFace `tokenizer.json`
 * (specifically `bpe_de_en_8k_linkclean`, GPT-2 ByteLevel pre-tokenizer + BPE merges).
 *
 * Guarantees exact token-ID parity with HuggingFace `tokenizers` and provides [wordTokenSpan]
 * to locate the exact token slice of a target word following context without the trailing-space
 * `Ġ` off-by-one bug.
 */
class ByteLevelBpeTokenizer private constructor(
    private val vocab: Map<String, Int>,
    private val idToToken: Array<String>,
    private val mergeRanks: Map<Pair<String, String>, Int>,
    private val addedTokens: Map<String, Int>,
    val eosTokenId: Int,
    val bosTokenId: Int,
    val padTokenId: Int,
    val unkTokenId: Int
) {
    val vocabSize: Int
        get() = idToToken.size

    internal fun coversByteAlphabet() = BYTE_TO_CHAR.all { it.toString() in vocab }

    private val bpeCache = ConcurrentHashMap<String, List<String>>()

    private val addedTokenRegex: Regex? = if (addedTokens.isEmpty()) {
        null
    } else {
        // Match longest added tokens first, identically to HuggingFace AddedToken splitting
        val pattern = addedTokens.keys
            .sortedByDescending { it.length }
            .joinToString("|") { Regex.escape(it) }
        Regex(pattern)
    }

    fun encode(text: String): IntArray {
        if (text.isEmpty()) return IntArray(0)
        val ids = ArrayList<Int>(text.length / 2 + 4)
        val specialRegex = addedTokenRegex
        if (specialRegex == null) {
            encodePlainSegment(text, ids)
            return ids.toIntArray()
        }
        var cursor = 0
        for (match in specialRegex.findAll(text)) {
            if (match.range.first > cursor) {
                encodePlainSegment(text.substring(cursor, match.range.first), ids)
            }
            val specialId = addedTokens[match.value]
            if (specialId != null) {
                ids.add(specialId)
            }
            cursor = match.range.last + 1
        }
        if (cursor < text.length) {
            encodePlainSegment(text.substring(cursor), ids)
        }
        return ids.toIntArray()
    }

    private fun encodePlainSegment(segment: String, outIds: MutableList<Int>) {
        if (segment.isEmpty()) return
        for (match in GPT2_PRETOKENIZER_REGEX.findAll(segment)) {
            val piece = match.value
            val byteEncoded = encodeBytesToUnicode(piece)
            val bpeTokens = applyBpe(byteEncoded)
            for (tok in bpeTokens) {
                outIds.add(vocab[tok] ?: unkTokenId)
            }
        }
    }

    fun decode(tokenIds: IntArray): String {
        if (tokenIds.isEmpty()) return ""
        val sb = StringBuilder(tokenIds.size * 4)
        for (id in tokenIds) {
            if (id in idToToken.indices && id != bosTokenId && id != eosTokenId && id != padTokenId && id != unkTokenId) {
                sb.append(idToToken[id])
            }
        }
        return decodeUnicodeToBytes(sb.toString())
    }

    fun decodeToken(tokenId: Int): String {
        if (tokenId !in idToToken.indices) return ""
        if (tokenId == bosTokenId || tokenId == eosTokenId || tokenId == padTokenId || tokenId == unkTokenId) return ""
        return decodeUnicodeToBytes(idToToken[tokenId])
    }

    /**
     * Returns `(fullTokenIds, wordStartIndex)` for `word` following `context`.
     *
     * Encodes `context.trimEnd()` WITHOUT trailing space and `context.trimEnd() + " " + word`,
     * then locates the exact longest common prefix so the leading `Ġword` token is NEVER skipped.
     *
     * Truncation invariants:
     * - Always preserves the complete target word span intact.
     * - Always retains at least 1 conditioning context token (never miscounting a target token as context).
     * - If the target word itself cannot fit in `maxTotalTokens - 1`, returns `(IntArray(0), 0)` so callers
     *   can cleanly reject the unscoreable input.
     */
    fun wordTokenSpan(context: String, word: String, maxTotalTokens: Int = 64): Pair<IntArray, Int> {
        if (word.isEmpty() || maxTotalTokens < 2) return IntArray(0) to 0
        val ctxClean = context.trimEnd()
        val fullIds: IntArray
        val ctxLen: Int
        if (ctxClean.isNotEmpty()) {
            val ctxIds = encode(ctxClean)
            fullIds = encode("$ctxClean $word")
            var lcp = 0
            while (lcp < ctxIds.size && lcp < fullIds.size && ctxIds[lcp] == fullIds[lcp]) {
                lcp++
            }
            ctxLen = lcp
        } else {
            val wordIds = encode(word)
            fullIds = IntArray(wordIds.size + 1)
            fullIds[0] = bosTokenId
            wordIds.copyInto(fullIds, destinationOffset = 1)
            ctxLen = 1
        }

        val wordLen = fullIds.size - ctxLen
        if (wordLen <= 0 || wordLen > maxTotalTokens - 1) {
            return IntArray(0) to 0
        }

        if (fullIds.size <= maxTotalTokens) {
            if (ctxLen >= 1) return fullIds to ctxLen
            // Condition on the start token when no context token survived the merge.
            val padded = IntArray(wordLen + 1)
            padded[0] = bosTokenId
            fullIds.copyInto(padded, destinationOffset = 1, startIndex = ctxLen, endIndex = fullIds.size)
            return padded to 1
        }

        val availCtx = maxTotalTokens - wordLen // guaranteed >= 1
        val keptCtxLen = ctxLen.coerceAtMost(availCtx)
        return if (keptCtxLen >= 1) {
            val trim = ctxLen - keptCtxLen
            val out = IntArray(keptCtxLen + wordLen)
            fullIds.copyInto(out, destinationOffset = 0, startIndex = trim, endIndex = ctxLen)
            fullIds.copyInto(out, destinationOffset = keptCtxLen, startIndex = ctxLen, endIndex = fullIds.size)
            out to keptCtxLen
        } else {
            val out = IntArray(1 + wordLen)
            out[0] = bosTokenId
            fullIds.copyInto(out, destinationOffset = 1, startIndex = ctxLen, endIndex = fullIds.size)
            out to 1
        }
    }

    private fun applyBpe(token: String): List<String> {
        bpeCache[token]?.let { return it }
        if (token.length <= 1) return listOf(token)

        var word = ArrayList<String>(token.length)
        for (ch in token) {
            word.add(ch.toString())
        }

        while (word.size > 1) {
            var bestRank = Int.MAX_VALUE
            var bestPair: Pair<String, String>? = null
            for (i in 0 until word.size - 1) {
                val pair = word[i] to word[i + 1]
                val rank = mergeRanks[pair]
                if (rank != null && rank < bestRank) {
                    bestRank = rank
                    bestPair = pair
                }
            }
            if (bestPair == null) break

            val (first, second) = bestPair
            val merged = first + second
            val nextWord = ArrayList<String>(word.size)
            var i = 0
            while (i < word.size) {
                if (i < word.size - 1 && word[i] == first && word[i + 1] == second) {
                    nextWord.add(merged)
                    i += 2
                } else {
                    nextWord.add(word[i])
                    i += 1
                }
            }
            word = nextWord
        }

        if (token.length <= 64 && bpeCache.size < MAX_CACHE_ENTRIES) {
            bpeCache[token] = word
        }
        return word
    }

    companion object {
        private const val MAX_CACHE_ENTRIES = 2048

        // Exact GPT-2 ByteLevel pre-tokenizer regex with Unicode character class semantics
        // so \s/\S match Unicode whitespace identically to HuggingFace ByteLevel(use_regex=True).
        // Android ART's ICU regex engine rejects Pattern.UNICODE_CHARACTER_CLASS; fall back to
        // an explicit Unicode whitespace class that behaves identically on Android ICU.
        private val GPT2_PRETOKENIZER_REGEX: Regex = try {
            java.util.regex.Pattern.compile(
                """'s|'t|'re|'ve|'m|'ll|'d| ?\p{L}+| ?\p{N}+| ?[^\s\p{L}\p{N}]+|\s+(?!\S)|\s+""",
                java.util.regex.Pattern.UNICODE_CHARACTER_CLASS
            ).toRegex()
        } catch (_: IllegalArgumentException) {
            java.util.regex.Pattern.compile(
                """'s|'t|'re|'ve|'m|'ll|'d| ?\p{L}+| ?\p{N}+| ?[^\s\p{Z}\u0085\p{L}\p{N}]+|[\s\p{Z}\u0085]+(?![^\s\p{Z}\u0085])|[\s\p{Z}\u0085]+"""
            ).toRegex()
        }

        private val BYTE_TO_CHAR: CharArray = buildByteToCharTable()
        private val CHAR_TO_BYTE: Map<Char, Byte> = buildCharToByteMap(BYTE_TO_CHAR)

        private fun buildByteToCharTable(): CharArray {
            val table = CharArray(256)
            val direct = HashSet<Int>()
            for (b in 33..126) direct.add(b)
            for (b in 161..172) direct.add(b)
            for (b in 174..255) direct.add(b)
            var extra = 0
            for (b in 0..255) {
                if (b in direct) {
                    table[b] = b.toChar()
                } else {
                    table[b] = (256 + extra).toChar()
                    extra++
                }
            }
            return table
        }

        private fun buildCharToByteMap(table: CharArray): Map<Char, Byte> {
            val map = HashMap<Char, Byte>(256)
            for (b in 0..255) {
                map[table[b]] = b.toByte()
            }
            return map
        }

        internal fun encodeBytesToUnicode(text: String): String {
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            val sb = StringBuilder(bytes.size)
            for (b in bytes) {
                sb.append(BYTE_TO_CHAR[b.toInt() and 0xFF])
            }
            return sb.toString()
        }

        internal fun decodeUnicodeToBytes(unicode: String): String {
            val out = ByteArray(unicode.length)
            var count = 0
            for (ch in unicode) {
                val b = CHAR_TO_BYTE[ch] ?: continue
                out[count++] = b
            }
            return String(out, 0, count, StandardCharsets.UTF_8)
        }

        private const val MAX_VOCAB_ID = 262_144

        fun fromFile(tokenizerJsonFile: File): ByteLevelBpeTokenizer {
            return fromJsonString(tokenizerJsonFile.readText(StandardCharsets.UTF_8))
        }

        fun fromJsonString(jsonText: String): ByteLevelBpeTokenizer {
            val root = Json.parseToJsonElement(jsonText).jsonObject
            val model = root["model"]!!.jsonObject
            val vocabObj = model["vocab"]!!.jsonObject

            val vocab = HashMap<String, Int>(vocabObj.size * 2)
            var maxId = 0
            for ((tok, el) in vocabObj) {
                val id = el.jsonPrimitive.int
                require(id in 0..MAX_VOCAB_ID) { "Invalid tokenizer vocab id: $id" }
                vocab[tok] = id
                if (id > maxId) maxId = id
            }

            // Include added_tokens (special tokens)
            val addedTokens = HashMap<String, Int>()
            root["added_tokens"]?.jsonArray?.forEach { item ->
                val obj = item.jsonObject
                val content = obj["content"]!!.jsonPrimitive.content
                val id = obj["id"]!!.jsonPrimitive.int
                require(id in 0..MAX_VOCAB_ID) { "Invalid tokenizer added_token id: $id" }
                require(content.isNotEmpty() && (content !in vocab || vocab[content] == id))
                vocab[content] = id
                addedTokens[content] = id
                if (id > maxId) maxId = id
            }

            require(vocab.size == maxId + 1 && vocab.values.toSet().size == vocab.size)
            fun special(name: String) = vocab["<|$name|>"] ?: vocab["<$name>"]
            val eosId = requireNotNull(special("eos"))
            val bosId = special("bos") ?: eosId
            val padId = requireNotNull(special("pad"))
            val unkId = requireNotNull(special("unk"))

            val idToToken = Array(maxId + 1) { "" }
            for ((tok, id) in vocab) {
                if (id in idToToken.indices) {
                    idToToken[id] = tok
                }
            }

            val mergesArr = model["merges"]!!.jsonArray
            val mergeRanks = HashMap<Pair<String, String>, Int>(mergesArr.size * 2)
            mergesArr.forEachIndexed { rank, el ->
                when (el) {
                    is JsonArray -> {
                        if (el.size == 2) {
                            mergeRanks[el[0].jsonPrimitive.content to el[1].jsonPrimitive.content] = rank
                        }
                    }
                    is JsonPrimitive -> {
                        val parts = el.content.split(' ')
                        if (parts.size == 2) {
                            mergeRanks[parts[0] to parts[1]] = rank
                        }
                    }
                    else -> Unit
                }
            }

            return ByteLevelBpeTokenizer(
                vocab = vocab,
                idToToken = idToToken,
                mergeRanks = mergeRanks,
                addedTokens = addedTokens,
                eosTokenId = eosId,
                bosTokenId = bosId,
                padTokenId = padId,
                unkTokenId = unkId
            )
        }
    }
}
