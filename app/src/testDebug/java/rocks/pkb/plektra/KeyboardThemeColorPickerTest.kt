package rocks.pkb.plektra

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w720dp-h640dp")
class KeyboardThemeColorPickerTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun presetSurvivesTwoColumnsBecomingOneAndOnlyApplyChangesTheSelectedField() {
        val restore = StateRestorationTester(compose)
        val theme = keyboardThemePresets().first()
        var applied: KeyboardThemePreset? = null
        var width = 520.dp
        restore.setContent {
            val pages = rememberSaveableStateHolder()
            val category: @Composable () -> Unit = {
                pages.SaveableStateProvider("category") {
                    Column(Modifier.width(width).verticalScroll(rememberScrollState())) {
                        KeyboardThemeColorsEditor(theme, theme, isSoftware = true) { applied = it }
                    }
                }
            }
            // Rotation also moves the saved category between different composition paths.
            if (width > 400.dp) Box { category() } else category()
        }
        compose.onNodeWithContentDescription("Text and icons").performScrollTo().performClick()
        compose.onNode(hasText("#F76300") and hasAnyAncestor(isDialog())).performScrollTo().performClick()
        compose.runOnIdle {
            assertNull(applied)
            width = 268.dp
        }
        restore.emulateSavedInstanceStateRestore()
        compose.onNode(hasSetTextAction()).assertTextContains("#F76300")
        compose.runOnIdle { assertNull(applied) }
        compose.onNodeWithText("Apply").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(theme.copy(textAndIcons = 0xFFF76300.toInt()), applied) }
    }

    @Test
    fun unfinishedHexRemainsEditableAndCannotBeAppliedAfterRestore() {
        val restore = StateRestorationTester(compose)
        var applied: Int? = null
        restore.setContent {
            KeyboardThemeColorPickerDialog(0xFFEFEFEF.toInt(), onDismiss = {}) { applied = it }
        }
        compose.onNode(hasSetTextAction()).performClick().performTextReplacement("#0abc")
        restore.emulateSavedInstanceStateRestore()
        compose.onNode(hasSetTextAction()).assertTextContains("#0ABC")
        compose.onNodeWithText("Apply").assertIsNotEnabled()
        compose.runOnIdle { assertNull(applied) }
        compose.onNode(hasSetTextAction()).performTextReplacement("#0abcde")
        compose.onNodeWithText("Apply").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(0xFF0ABCDE.toInt(), applied) }
    }
}
