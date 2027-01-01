package rocks.pkb.plektra.update

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReleaseNotesTest {
    @Test fun bundledNotesMatchBothChannelsInEveryAppLanguage() {
        val context = RuntimeEnvironment.getApplication()
        val translations = mutableSetOf<List<String>>()
        for (locale in listOf("en", "de", "el", "es", "fr", "hy", "it", "pl", "ru", "uk", "vi")) {
            val stable = ReleaseNotesSummary.fallback(context, "27.01", locale)
            assertEquals("27.01", stable.version)
            assertTrue(stable.highlights.isNotEmpty())
            assertTrue(stable.improvements.isNotEmpty())
            assertTrue(stable.bugFixes.isNotEmpty())
            assertTrue(translations.add(stable.highlights))
            assertEquals(stable, ReleaseNotesSummary.fallback(context, "nightly/27.01-nightly.01.173244Z", "$locale-CH"))
        }
        assertEquals(ReleaseNotesSummary.fallback(context, "27.01", "en"),
            ReleaseNotesSummary.fallback(context, "27.01-nightly", "unlisted"))
    }

    @Test fun onlyAcceptNotesForTheRequestedVersion() {
        for (version in listOf("26.12", "", "27.02")) {
            assertNull(parseReleaseNotesJson("""{"version":"$version","highlights":["old"]}""", "27.01"))
        }
        assertNull(parseReleaseNotesJson("""{"highlights":["old"]}""", "27.01"))
        assertNull(parseReleaseNotesJson("""{"version":"27.01","highlights":[]}""", "27.01"))
        val notes = parseReleaseNotesJson(
            """{"version":"27.01","highlights":["one"],"docsUrl":"https://pkb.rocks.example/"}""", "27.01")
        assertEquals("https://pkb.rocks/", notes?.docsUrl)
    }
}
