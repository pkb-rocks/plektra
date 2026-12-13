package rocks.pkb.plektra

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModernKeyboardThemeFamiliesTest {
    private val families = listOf("Slate", "Meadow", "Ink", "Dusk")

    @Test
    fun everyFamilyHasLightAndDarkPresets() {
        val names = modernKeyboardThemeFamilies().map { it.name }
        assertEquals(families.flatMap { listOf("$it Light", "$it Dark") }, names)
    }

    @Test
    fun presetsAreAddedAfterTheExistingOnesWithUniqueNames() {
        val names = keyboardThemePresets().map { it.name }
        assertEquals(names.size, names.toSet().size)
        assertEquals("Plektra Dark", names.first())
        assertTrue(names.takeLast(8) == modernKeyboardThemeFamilies().map { it.name })
    }

    @Test
    fun keyLabelsKeepReadableContrast() {
        modernKeyboardThemeFamilies().forEach { preset ->
            listOf(preset.normalKey, preset.specialKey, preset.suggestion).forEach { surface ->
                val ratio = contrast(preset.textAndIcons, surface)
                assertTrue("${preset.name}: $ratio", ratio >= 4.5)
            }
        }
    }

    private fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    private fun luminance(color: Int): Double {
        fun channel(shift: Int): Double {
            val c = ((color shr shift) and 0xFF) / 255.0
            return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
    }
}
