package rocks.pkb.plektra

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class KeyboardTextScalePreviewTest {
    @Test
    fun bothRowsUseTheActiveKeyboardTextColorAfterRescaling() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.getPreferences(context).edit().clear().commit()
        SettingsManager.setSoftwareKeyboardMode(context, SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL)
        val target = SettingsManager.KeyboardThemeTarget.SOFTWARE
        val light = SettingsManager.defaultKeyboardTheme().copy(
            textAndIcons = 0xFF173151.toInt(),
            suggestion = 0xFFF8FAFC.toInt()
        )
        SettingsManager.setKeyboardThemeAssignmentMode(context, target, SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FIXED)
        SettingsManager.setKeyboardTheme(context, target, light)
        val preview = KeyboardTextScalePreview(context)
        preview.setScale(1.2f)
        val words = context.getString(R.string.keyboard_text_size_preview_words).split("|")
        val colors = mutableListOf<Int>()
        fun collect(view: View) {
            if (view is TextView && view.text.toString() in words) colors.add(view.currentTextColor)
            if (view is ViewGroup) repeat(view.childCount) { collect(view.getChildAt(it)) }
        }
        collect(preview)
        assertEquals(List(6) { light.textAndIcons }, colors)
    }
}
