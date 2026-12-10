package rocks.pkb.plektra.data.variation

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import rocks.pkb.plektra.SettingsManager
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class VariationRepositoryCacheTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val savedFile get() = File(context.filesDir, "variations.json")

    @Before
    fun setUp() {
        SettingsManager.getPreferences(context).edit().clear().commit()
        savedFile.delete()
        VariationRepository.invalidateCache()
    }

    @After
    fun tearDown() {
        savedFile.delete()
        VariationRepository.invalidateCache()
    }

    @Test
    fun loadVariations_returnsCachedInstanceForIdenticalInputsAndInvalidatesOnLayoutChange() {
        val first = VariationRepository.loadVariations(context.assets, context, "qwerty")
        val second = VariationRepository.loadVariations(context.assets, context, "qwerty")
        assertSame(first, second)

        val qwertz = VariationRepository.loadVariations(context.assets, context, "qwertz")
        assertNotSame(first, qwertz)
        assertEquals("ü", qwertz['u']?.first())
        assertNotEquals(first['u'], qwertz['u'])
    }

    @Test
    fun loadVariations_invalidatesImmediatelyOnCustomSaveAndReset() {
        val initial = VariationRepository.loadVariations(context.assets, context, "qwerty")

        SettingsManager.saveVariations(context, mapOf("a" to listOf("á")))
        val savedFirst = VariationRepository.loadVariations(context.assets, context, "qwerty")
        assertNotSame(initial, savedFirst)
        assertEquals(listOf("á"), savedFirst['a'])

        // Back-to-back same-length custom write must still invalidate via customWriteGeneration.
        SettingsManager.saveVariations(context, mapOf("a" to listOf("à")))
        val savedSecond = VariationRepository.loadVariations(context.assets, context, "qwerty")
        assertNotSame(savedFirst, savedSecond)
        assertEquals(listOf("à"), savedSecond['a'])

        SettingsManager.resetVariationsToDefault(context)
        val afterReset = VariationRepository.loadVariations(context.assets, context, "qwerty")
        assertNotSame(savedSecond, afterReset)
        assertEquals(initial['a'], afterReset['a'])
    }
}
