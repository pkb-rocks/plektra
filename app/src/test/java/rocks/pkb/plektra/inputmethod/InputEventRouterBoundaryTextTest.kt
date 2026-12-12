package rocks.pkb.plektra.inputmethod

import android.content.Context
import rocks.pkb.plektra.core.suggestions.ReplacementEditor
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.core.AutoCorrectionManager
import rocks.pkb.plektra.core.AutoSpaceTracker
import rocks.pkb.plektra.core.ModifierStateController
import rocks.pkb.plektra.core.NavModeController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class InputEventRouterBoundaryTextTest {

    private lateinit var context: Context
    private lateinit var router: InputEventRouter
    private lateinit var autoCorrectionManager: AutoCorrectionManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        SettingsManager.getPreferences(context).edit().clear().commit()
        AutoSpaceTracker.clear()
        SettingsManager.saveCustomAutoCorrections(context, "test", mapOf("teh" to "the"))
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("test"))
        AutoCorrector.loadCorrections(context.assets, context)
        router = InputEventRouter(
            context,
            NavModeController(context, ModifierStateController(300L))
        )
        autoCorrectionManager = AutoCorrectionManager(context)
    }

    @Test
    fun generatedPunctuationUsesLegacyCorrectionBeforeCommittingBoundary() {
        listOf('?', '!', ':', ',', '.', ';').forEach { boundary ->
            val inputConnection = ReplacementEditor(context, "teh")

            val handled = router.handleBoundaryText(
                context = context,
                text = boundary.toString(),
                inputConnection = inputConnection,
                shouldDisableSuggestions = true,
                isAutoCorrectEnabled = true,
                autoCorrectionManager = autoCorrectionManager,
                updateStatusBar = {}
            )

            assertTrue("Expected '$boundary' to be handled", handled)
            assertEquals("the$boundary", inputConnection.text)
        }
    }

    @Test
    fun frenchSpacingDoesNotRetryARefusedCommitOrDropPunctuationWithoutAnOffset() {
        SettingsManager.setFrenchPunctuationSpacing(context, true)
        SettingsManager.setFrenchPunctuationOnlyFrenchLayouts(context, false)
        for (canLocate in listOf(true, false)) {
            val attempts = mutableListOf<String>()
            val editor = object : ReplacementEditor(context, "Bonjour ") {
                override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int) =
                    if (canLocate) super.getSurroundingText(beforeLength, afterLength, flags) else null
                override fun getExtractedText(request: android.view.inputmethod.ExtractedTextRequest?, flags: Int) =
                    if (canLocate) super.getExtractedText(request, flags) else null
                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    attempts.add(text.toString())
                    if (canLocate && attempts.size == 1) return false
                    return super.commitText(text, newCursorPosition)
                }
            }
            assertTrue(router.handleBoundaryText(context, "?", editor, false, false, autoCorrectionManager, {}))
            assertEquals(listOf(if (canLocate) "\u202f?" else "?"), attempts)
            assertEquals(if (canLocate) "Bonjour " else "Bonjour ?", editor.text)
        }
    }

    @Test
    fun apostrophesAndNonBoundaryTextStayOnCharacterPath() {
        listOf("'", "’", "a", "🙂").forEach { text ->
            val inputConnection = ReplacementEditor(context, "teh")

            val handled = router.handleBoundaryText(
                context = context,
                text = text,
                inputConnection = inputConnection,
                shouldDisableSuggestions = true,
                isAutoCorrectEnabled = true,
                autoCorrectionManager = autoCorrectionManager,
                updateStatusBar = {}
            )

            assertFalse("Expected '$text' to stay on the character path", handled)
            assertEquals("teh", inputConnection.text)
        }
    }
}
