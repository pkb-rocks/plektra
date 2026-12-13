package rocks.pkb.plektra

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h720dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SymCustomizationScreenTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var context: Context
    private var shared: String? = null

    private fun row(title: Int) = compose.onNodeWithText(context.getString(title))

    private fun show(id: String) {
        compose.setContent {
            context = LocalContext.current
            CompositionLocalProvider(
                LocalSettingHighlightId provides id,
                LocalSettingLinkLongPress provides { shared = it }
            ) {
                SymCustomizationScreen(onBack = {})
            }
        }
        compose.waitForIdle()
        val entry = requireNotNull(SettingLinkRegistry.byId(id))
        val intent = requireNotNull(entry.externalSettingIntent(context))
        assertEquals(SymCustomizationActivity::class.java.name, intent.component?.className)
        assertEquals(id, intent.getStringExtra(SymCustomizationActivity.EXTRA_SETTING_ID))
        assertEquals(listOf(R.string.settings_title, R.string.modifiers_title, R.string.sym_customize_title),
            SettingLinkRegistry.breadcrumbTitles(entry.route))
    }

    @Test
    fun narrowSymPageKeepsTheDeviceTitleReadableAndSharesParentWithoutToggling() {
        show("sym.pages")
        val title = row(R.string.sym_cycle_device_layer).performScrollTo().assertIsDisplayed()
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertTrue(layouts.single().lineCount <= 2)
        assertFalse(layouts.single().toString(), layouts.single().hasVisualOverflow)

        val before = SettingsManager.getSymAutoClose(context)
        val parent = row(R.string.sym_auto_close_title).performScrollTo()
        parent.performClick()
        compose.waitForIdle()
        assertEquals(!before, SettingsManager.getSymAutoClose(context))
        parent.performTouchInput { longClick() }
        compose.runOnIdle { assertEquals(SettingLinkIds.SYM_AUTO_CLOSE, shared) }
        assertEquals(!before, SettingsManager.getSymAutoClose(context))
    }

    @Test
    fun arrowActionsFollowTheSamePageDuringAnUnfinishedMove() {
        show("sym.pages")
        val original = SettingsManager.getSymPagesConfig(context)
        val title = context.getString(R.string.sym_cycle_device_layer)
        val up = context.getString(R.string.sym_move_up) + " " + title
        val down = context.getString(R.string.sym_move_down) + " " + title
        val expected = original.normalizedOrder().toMutableList()
        assertEquals(SymPagesConfig.PAGE_DEVICE, expected.first())
        compose.mainClock.autoAdvance = false
        try {
            for ((from, to) in listOf(0 to 1, 1 to 2, 2 to 1, 1 to 0)) {
                val action = if (to < from) up else down
                compose.onNodeWithContentDescription(action).performClick()
                compose.mainClock.advanceTimeByFrame()
                expected.add(to, expected.removeAt(from))
                assertEquals(expected, SettingsManager.getSymPagesConfig(context).normalizedOrder())
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        assertEquals(original, SettingsManager.getSymPagesConfig(context))
    }

    @Test
    fun dependentSymRowSharesItsOwnLinkWithoutChangingEitherToggle() {
        show(SettingLinkIds.SYM_AUTO_CLOSE_TOUCH)
        val parent = SettingsManager.getSymAutoClose(context)
        val child = SettingsManager.getSymAutoCloseOnTouch(context)
        row(R.string.sym_auto_close_touch_title).performScrollTo().performTouchInput { longClick() }
        compose.runOnIdle { assertEquals(SettingLinkIds.SYM_AUTO_CLOSE_TOUCH, shared) }
        assertEquals(parent, SettingsManager.getSymAutoClose(context))
        assertEquals(child, SettingsManager.getSymAutoCloseOnTouch(context))
    }
}
