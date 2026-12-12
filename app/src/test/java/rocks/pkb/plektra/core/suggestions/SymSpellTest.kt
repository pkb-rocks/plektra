package rocks.pkb.plektra.core.suggestions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SymSpellTest {

    @Test
    fun testExactMatch() {
        val symSpell = SymSpell()
        symSpell.addWord("hallo", 100)
        
        val results = symSpell.lookup("hallo")
        assertEquals(1, results.size)
        assertEquals("hallo", results[0].term)
        assertEquals(0, results[0].distance)
        assertEquals(100, results[0].frequency)
    }

    @Test
    fun testBasicTypo_Substitution() {
        val symSpell = SymSpell()
        symSpell.addWord("hallo", 100)
        
        // 'hxllo' (Substitution: a -> x)
        val results = symSpell.lookup("hxllo")
        assertTrue(results.any { it.term == "hallo" && it.distance == 1 })
    }

    @Test
    fun testBasicTypo_Deletion() {
        val symSpell = SymSpell()
        symSpell.addWord("hallo", 100)
        
        // 'hllo' (Deletion: a)
        val results = symSpell.lookup("hllo")
        assertTrue(results.any { it.term == "hallo" && it.distance == 1 })
    }

    @Test
    fun testBasicTypo_Insertion() {
        val symSpell = SymSpell()
        symSpell.addWord("hallo", 100)
        
        // 'haallo' (Insertion: a)
        val results = symSpell.lookup("haallo")
        assertTrue(results.any { it.term == "hallo" && it.distance == 1 })
    }

    @Test
    fun testFrequencyRanking() {
        val symSpell = SymSpell()
        symSpell.addWord("hallo", 10)
        symSpell.addWord("halle", 100)
        
        // 'hallx' is distance 1 to both. 'halle' has higher frequency.
        val results = symSpell.lookup("hallx")
        assertEquals(2, results.size)
        assertEquals("halle", results[0].term)
        assertEquals("hallo", results[1].term)
    }

    @Test
    fun testDamerauLevenshtein_Transposition() {
        val symSpell = SymSpell()
        symSpell.addWord("hallo", 100)
        
        // 'halol' (Transposition: l and o)
        val results = symSpell.lookup("halol")
        assertTrue("Sollte 'hallo' finden via Transposition", results.any { it.term == "hallo" && it.distance == 1 })
    }

    @Test
    fun testPrefixLogic_LongWords() {
        // Default prefixLength is 7
        val symSpell = SymSpell(prefixLength = 7)
        val longWord = "donaudampfschiff"
        symSpell.addWord(longWord, 100)
        
        // Tippfehler im Suffix (außerhalb des Präfixes)
        // 'donaudampfschixf' -> 'donaudampfschiff'
        val typoSuffix = "donaudampfschixf"
        val resultsSuffix = symSpell.lookup(typoSuffix)
        assertTrue("Sollte Tippfehler im Suffix korrigieren", resultsSuffix.any { it.term == longWord })

        // Tippfehler im Präfix
        // 'donaxdampfschiff' -> 'donaudampfschiff'
        val typoPrefix = "donaxdampfschiff"
        val resultsPrefix = symSpell.lookup(typoPrefix)
        assertTrue("Sollte Tippfehler im Präfix korrigieren", resultsPrefix.any { it.term == longWord })
    }

    @Test
    fun suffixIndexRetainsAllTermsSharingRepeatedDeletes() {
        val symSpell = SymSpell(prefixLength = 4)
        // No prefix deletes. Dropping either t in "tton" yields the same suffix key.
        symSpell.loadSerialized(mapOf("button" to 10, "mutton" to 30, "sutton" to 20), emptyMap())
        assertTrue(symSpell.lookup("cutxon").isEmpty())
        val results = symSpell.lookup("cutxon", includeSuffixIndex = true)
        assertEquals(listOf("mutton", "sutton", "button"), results.map { it.term })
        assertTrue(results.all { it.distance == 2 })
    }

    @Test
    fun extendedLookupMatchesFullDistanceAcrossBothWindowEdges() {
        val term = "abcdefghijklm"
        val spell = SymSpell(prefixLength = 4)
        spell.loadSerialized(mapOf(term to 120), emptyMap())
        spell.prepareLongWordIndex()
        fun edits(word: String) = buildSet {
            for (i in word.indices) {
                add(word.removeRange(i, i + 1))
                add(word.replaceRange(i, i + 1, "x"))
                add(word.replaceRange(i, i, "x"))
                if (i > 0) add(word.replaceRange(i - 1, i + 1, "${word[i]}${word[i - 1]}"))
            }
            add(word + "x")
        }
        for (one in edits(term)) {
            assertEquals(one, 1, spell.lookup(one, includeSuffixIndex = true, maxEditDistanceOverride = 1).single().distance)
            for (two in edits(one)) {
                val expected = damerauDistanceLimited(two, term, 2)
                val result = spell.lookup(two, includeSuffixIndex = true)
                assertEquals(two, expected, result.singleOrNull()?.distance ?: -1)
                val single = spell.lookup(two, includeSuffixIndex = true, maxEditDistanceOverride = 1)
                assertEquals(two, expected in 0..1, single.isNotEmpty())
            }
        }
    }

    @Test
    fun warmedIndexStillFindsNewPersonalWordsAndTheirEdits() {
        val spell = SymSpell(prefixLength = 4)
        spell.loadSerialized(mapOf("fahrradreifen" to 120), emptyMap())
        spell.prepareLongWordIndex()
        spell.addWord("gartenwerkstatt", 250)
        spell.addWord("gartenwerkstatt", 255)
        spell.addWord("kurz", 200)
        for ((word, edits) in listOf(
            "gartenwerkstatx" to 1, "xartenwerkstatt" to 1, "xyrtenwerkstatt" to 2, "xartenwerkstatx" to 2
        )) {
            val match = spell.lookup(word, includeSuffixIndex = true, maxEditDistanceOverride = edits).single()
            assertEquals("gartenwerkstatt", match.term)
            assertEquals(255, match.frequency)
            assertEquals(edits, match.distance)
        }
        assertEquals("fahrradreifen", spell.lookup("fahrardreifen", includeSuffixIndex = true).single().term)
    }

    @Test
    fun testLoadSerialized() {
        val symSpell = SymSpell(maxEditDistance = 2, prefixLength = 7)
        
        // Simuliere serialisierte Daten
        val terms = mapOf("apfel" to 50, "birne" to 40)
        val deletesMap = mapOf(
            "apfel" to listOf("apfel"),
            "apfe" to listOf("apfel"),
            "apfl" to listOf("apfel"),
            "birne" to listOf("birne"),
            "birn" to listOf("birne")
        )
        
        symSpell.loadSerialized(terms, deletesMap)
        
        // Prüfe ob 'apfel' gefunden wird (exakt)
        val exact = symSpell.lookup("apfel")
        assertEquals(1, exact.size)
        assertEquals("apfel", exact[0].term)
        
        // Prüfe ob 'apfe' korrigiert wird (Distanz 1)
        val typo = symSpell.lookup("apfl")
        assertTrue(typo.any { it.term == "apfel" })
        
        // Prüfe ob 'birne' existiert
        assertTrue(symSpell.lookup("birne").any { it.term == "birne" })
    }

    @Test
    fun testEmptyInput() {
        val symSpell = SymSpell()
        symSpell.addWord("hallo", 100)
        
        assertTrue(symSpell.lookup("").isEmpty())
    }

    @Test
    fun testMaxEditDistance() {
        val symSpell = SymSpell(maxEditDistance = 2)
        symSpell.addWord("hallo", 100)
        
        // Distanz 2: 'hxllo' -> 'hallo' (Substitution 1), 'hxxlo' -> 'hallo' (Substitution 2)
        assertTrue(symSpell.lookup("hxxlo").any { it.term == "hallo" && it.distance == 2 })
        
        // Distanz 3: 'hxxxo' -> 'hallo' (Sollte nicht gefunden werden bei max=2)
        assertTrue(symSpell.lookup("hxxxo").none { it.term == "hallo" })
    }

    @Test
    fun testShortWords() {
        val symSpell = SymSpell(maxEditDistance = 2)
        symSpell.addWord("io", 100)
        symSpell.addWord("il", 100)
        
        // 'i' should find 'io' and 'il' (distance 1)
        val results = symSpell.lookup("i")
        assertTrue(results.any { it.term == "io" })
        assertTrue(results.any { it.term == "il" })
    }
}

