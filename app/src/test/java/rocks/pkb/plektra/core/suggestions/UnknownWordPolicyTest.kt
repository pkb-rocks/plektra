package rocks.pkb.plektra.core.suggestions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnknownWordPolicyTest {

    @Test
    fun countsOnlyLetterWordsOfThreeToFortyEightCharacters() {
        listOf("Plektra", "zorblax", "don't", "l’été", "Ölmühle").forEach { word ->
            assertTrue(word, UnknownWordPolicy.isCountable(word))
        }
        listOf(
            "ab", "a'b", "abc1", "2go", "mp3", "user@example", "example.com", "foo-bar", "foo_bar",
            "'tis", "abc'", "x".repeat(49), ""
        ).forEach { word ->
            assertFalse(word, UnknownWordPolicy.isCountable(word))
        }
        assertTrue(UnknownWordPolicy.isCountable("x".repeat(48)))
    }

    @Test
    fun keyIgnoresCaseAndApostropheVariants() {
        assertEquals("don't", UnknownWordPolicy.keyFor("DON’T"))
        assertEquals(UnknownWordPolicy.keyFor("Plektra"), UnknownWordPolicy.keyFor("pLEKTRA"))
    }

    @Test
    fun capitalsFromSentenceStartOrCapsLockDoNotChooseTheSpelling() {
        assertTrue(UnknownWordPolicy.mayOnlyReflectAutomaticCapitals("Plektra", sentenceStart = true))
        assertTrue(UnknownWordPolicy.mayOnlyReflectAutomaticCapitals("PLEKTRA", sentenceStart = false))
        assertFalse(UnknownWordPolicy.mayOnlyReflectAutomaticCapitals("Plektra", sentenceStart = false))
        assertFalse(UnknownWordPolicy.mayOnlyReflectAutomaticCapitals("plektra", sentenceStart = true))
        assertFalse(UnknownWordPolicy.mayOnlyReflectAutomaticCapitals("PlekTra", sentenceStart = true))
    }

    @Test
    fun wordStandsWhenSeparatedBySpaceAndOptionalSentencePunctuation() {
        listOf(
            "zorblax ",
            "Hi zorblax ",
            "Hi zorblax. ",
            "Hi zorblax, ",
            "Hi zorblax!  ",
            "(zorblax) ",
            "„zorblax“ ",
            "Hi zorblax\n",
            "Hi zorblax (",
            "say zorblax… "
        ).forEach { before ->
            assertTrue(before, UnknownWordPolicy.standsAsFinishedWord(before, "zorblax"))
        }
        assertTrue(UnknownWordPolicy.standsAsFinishedWord("we don’t ", "don't"))
    }

    @Test
    fun wordDoesNotStandWhenEditedJoinedOrPartOfAnAddress() {
        listOf(
            // Deleted or changed after its boundary
            "Hi zorbla ",
            "Hi zorblaxe ",
            "Hi zorblax",
            "Hi other ",
            "",
            // Continued without a space: abbreviation, URL or address part
            "zorblax.",
            "www.zorblax.",
            "Hi zorblax@",
            "Hi zorblax/",
            // Preceded by a joining character
            "user@zorblax ",
            "example.zorblax ",
            "#zorblax ",
            "/zorblax ",
            "Hizorblax ",
            "Hi zorblax-- "
        ).forEach { before ->
            assertFalse(before, UnknownWordPolicy.standsAsFinishedWord(before, "zorblax"))
        }
    }
}
