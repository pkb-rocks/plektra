package rocks.pkb.plektra.settings

import android.content.Context
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import rocks.pkb.plektra.BuildConfig
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.backup.PreferenceSchemas

class SettingsEngineTest {

    private fun newEngine(initial: Map<String, Any?> = emptyMap()): SettingsEngine =
        SettingsEngine(
            registry = PlektraSettingsCatalog.createRegistry(),
            backing = InMemoryKeyValueBacking(initial)
        )

    @Test
    fun `all backup-included specs match BackupContract preference types`() {
        val registry = PlektraSettingsCatalog.createRegistry()
        registry.backupPreferenceTypes().forEach { (key, expectedType) ->
            val existing = PreferenceSchemas.expectedType("plektra_prefs", key)
            if (existing != null) {
                assertEquals("Type mismatch for backup key $key", existing, expectedType)
            }
        }
        assertTrue(registry.allSpecs().size >= 20)
        assertTrue(registry.directBootKeys().contains("hardware_only_mode"))
        assertTrue(registry.specsBySyncScope(SyncScope.DEVICE_OVERRIDE).any { it.storageKey == "hardware_only_mode" })
    }

    @Test
    fun `explainEffective distinguishes stored preference from active context`() {
        val engine = newEngine(mapOf("suggestions_enabled" to true))
        val normal = engine.explainEffective(listOf("suggestions.enabled"), EffectiveContext())
        assertTrue(normal["suggestions.enabled"]!!.isEffective)
        assertEquals(true, normal["suggestions.enabled"]!!.effectiveValue)

        val passwordCtx = EffectiveContext(isPasswordOrRestrictedField = true)
        val inPassword = engine.explainEffective(listOf("suggestions.enabled"), passwordCtx)
        assertFalse(inPassword["suggestions.enabled"]!!.isEffective)
        assertEquals(true, inPassword["suggestions.enabled"]!!.storedValue)
        assertEquals(false, inPassword["suggestions.enabled"]!!.effectiveValue)
        assertNotNull(inPassword["suggestions.enabled"]!!.reason)
    }

    @Test
    fun `planPatch applyPlan and rollback enforce revisions atomically`() {
        val engine = newEngine()
        val initialRev = engine.revision

        val plan = engine.planPatch(
            changes = mapOf(
                "bar.hardware_only_mode" to true,
                "bar.text_scale" to 1.25f
            ),
            expectedRevision = initialRev
        )
        assertTrue(plan.isValid)
        assertEquals(2, plan.changes.size)

        val applied = engine.applyPlan(plan.planId)
        assertTrue(applied is ApplyPlanResult.Applied)
        val appliedOk = applied as ApplyPlanResult.Applied
        assertEquals(initialRev + 1, appliedOk.newRevision)
        assertEquals(true, engine.get(PlektraSettingsCatalog.hardwareOnlyMode))
        assertEquals(1.25f, engine.get(PlektraSettingsCatalog.keyboardBarTextScale), 0.001f)

        // Stale plan with old revision must be rejected
        val stalePlan = engine.planPatch(
            changes = mapOf("bar.hardware_only_mode" to false),
            expectedRevision = initialRev
        )
        assertFalse(stalePlan.isValid)

        // Rollback restores exact previous values
        val rolled = engine.rollback(appliedOk.undoToken.tokenId)
        assertTrue(rolled is RollbackResult.Restored)
        assertEquals(false, engine.get(PlektraSettingsCatalog.hardwareOnlyMode))
        assertEquals(1.0f, engine.get(PlektraSettingsCatalog.keyboardBarTextScale), 0.001f)
    }

    @Test
    fun `planPatch rejects out-of-range and unknown keys`() {
        val engine = newEngine()
        val plan = engine.planPatch(
            changes = mapOf(
                "bar.text_scale" to 9.0f,
                "speech.secret_api_key" to "sk-123"
            ),
            expectedRevision = engine.revision
        )
        assertFalse(plan.isValid)
        assertEquals(2, plan.errors.size)
    }

    @Test
    fun `searchCapabilities finds matching settings and curated recipes`() {
        val engine = newEngine()
        val res = engine.searchCapabilities("hardware forward delete")
        assertTrue(res.settings.any { it.id == "modifiers.shift_backspace_delete" })
        assertTrue(res.recipes.any { it.id == "recipe.hardware_power_typing" })
    }

    @Test
    fun `stale rollback is rejected and duplicate aliases in planPatch are rejected`() {
        val engine = newEngine()
        val dup = engine.planPatch(
            changes = mapOf("bar.text_scale" to 1.1f, "keyboard_bar_text_scale" to 1.2f),
            expectedRevision = engine.revision
        )
        assertFalse(dup.isValid)

        val p1 = engine.planPatch(mapOf("bar.text_scale" to 1.1f), engine.revision)
        val a1 = engine.applyPlan(p1.planId) as ApplyPlanResult.Applied

        val p2 = engine.planPatch(mapOf("bar.text_scale" to 1.3f), engine.revision)
        assertTrue(engine.applyPlan(p2.planId) is ApplyPlanResult.Applied)

        // Rolling back a1 after a2 must be rejected so a2 is not silently overwritten
        val staleRollback = engine.rollback(a1.undoToken.tokenId)
        assertTrue(staleRollback is RollbackResult.Rejected)
        assertEquals(1.3f, engine.get(PlektraSettingsCatalog.keyboardBarTextScale), 0.001f)
    }

    @Test
    fun `SharedPreferencesBacking getTyped avoids getAll on happy path and falls back on ClassCastException`() {
        val prefs = TrackingSharedPreferences(
            mutableMapOf<String, Any?>(
                PlektraSettingsCatalog.hardwareOnlyMode.storageKey to true,
                PlektraSettingsCatalog.keyboardBarTextScale.storageKey to 1.25f,
                PlektraSettingsCatalog.altModifierBinding.storageKey to "sym",
                "test_string_set_key" to setOf("de", "fr"),
                "test_int_key" to 42,
                "test_long_key" to 123456789L
            )
        )
        val backing = SharedPreferencesBacking(prefs)
        val engine = SettingsEngine(
            registry = PlektraSettingsCatalog.createRegistry(),
            backing = backing
        )

        assertEquals(true, engine.get(PlektraSettingsCatalog.hardwareOnlyMode))
        assertEquals(1.25f, engine.get(PlektraSettingsCatalog.keyboardBarTextScale), 0.001f)
        assertEquals("sym", engine.get(PlektraSettingsCatalog.altModifierBinding))
        assertEquals(
            setOf("de", "fr"),
            backing.getTyped("test_string_set_key", rocks.pkb.plektra.backup.PreferenceValueType.STRING_SET)
        )
        assertEquals(42, backing.getTyped("test_int_key", rocks.pkb.plektra.backup.PreferenceValueType.INT))
        assertEquals(123456789L, backing.getTyped("test_long_key", rocks.pkb.plektra.backup.PreferenceValueType.LONG))
        // Missing key should also resolve default without calling getAll()
        assertEquals(false, engine.get(PlektraSettingsCatalog.sharedRowVariationsFirst))
        assertEquals(0, prefs.getAllCalls)

        // Legacy type-mismatched value: string "true" stored under a boolean key
        prefs.values[PlektraSettingsCatalog.hardwareOnlyMode.storageKey] = "true"
        assertEquals(true, engine.get(PlektraSettingsCatalog.hardwareOnlyMode))
        assertEquals(1, prefs.getAllCalls)
    }

    @Test
    fun `SettingsManager settingsEngine caches per SharedPreferences identity and isolates distinct instances`() {
        val prefs1 = TrackingSharedPreferences(
            mutableMapOf(PlektraSettingsCatalog.hardwareOnlyMode.storageKey to true)
        )
        val prefs2 = TrackingSharedPreferences(
            mutableMapOf(PlektraSettingsCatalog.hardwareOnlyMode.storageKey to false)
        )
        val context1 = Mockito.mock(Context::class.java)
        val context1Again = Mockito.mock(Context::class.java)
        val context2 = Mockito.mock(Context::class.java)
        Mockito.`when`(context1.getSharedPreferences("plektra_prefs", Context.MODE_PRIVATE)).thenReturn(prefs1)
        Mockito.`when`(context1Again.getSharedPreferences("plektra_prefs", Context.MODE_PRIVATE)).thenReturn(prefs1)
        Mockito.`when`(context2.getSharedPreferences("plektra_prefs", Context.MODE_PRIVATE)).thenReturn(prefs2)

        val engine1 = SettingsManager.settingsEngine(context1)
        val engine1Again = SettingsManager.settingsEngine(context1Again)
        assertSame(engine1, engine1Again)
        assertTrue(engine1.get(PlektraSettingsCatalog.hardwareOnlyMode))

        val engine2 = SettingsManager.settingsEngine(context2)
        assertNotSame(engine1, engine2)
        assertFalse(engine2.get(PlektraSettingsCatalog.hardwareOnlyMode))
    }

    @Test
    fun `compound, neural LM, and Slot-2 phrase specs enforce safe defaults and effectiveness rules`() {
        val defaultEngine = newEngine()

        // Direct Nightly enables compound auto-replace and neural reranking by default.
        val nightlyDefault = BuildConfig.RELEASE_CHANNEL == "nightly" && !BuildConfig.IS_FDROID_BUILD
        assertTrue(defaultEngine.get(PlektraSettingsCatalog.compoundSuggestionsEnabled))
        assertEquals(nightlyDefault, defaultEngine.get(PlektraSettingsCatalog.compoundAutocorrectEnabled))
        assertEquals(nightlyDefault, defaultEngine.get(PlektraSettingsCatalog.neuralLmRerankEnabled))
        assertFalse(defaultEngine.get(PlektraSettingsCatalog.multiWordSlot2Enabled))

        // Enable all 4 and verify password/restricted suppression
        val allOnEngine = newEngine(
            mapOf(
                PlektraSettingsCatalog.compoundSuggestionsEnabled.storageKey to true,
                PlektraSettingsCatalog.compoundAutocorrectEnabled.storageKey to true,
                PlektraSettingsCatalog.neuralLmRerankEnabled.storageKey to true,
                PlektraSettingsCatalog.multiWordSlot2Enabled.storageKey to true
            )
        )
        val ids = listOf(
            PlektraSettingsCatalog.compoundSuggestionsEnabled.id,
            PlektraSettingsCatalog.compoundAutocorrectEnabled.id,
            PlektraSettingsCatalog.neuralLmRerankEnabled.id,
            PlektraSettingsCatalog.multiWordSlot2Enabled.id
        )
        val inPassword = allOnEngine.explainEffective(ids, EffectiveContext(isPasswordOrRestrictedField = true))
        for (id in ids) {
            assertEquals(false, inPassword[id]!!.effectiveValue)
            assertFalse(inPassword[id]!!.isEffective)
        }

        // Hardware-only mode hides suggestion strip features
        val inHwOnly = allOnEngine.explainEffective(
            listOf(PlektraSettingsCatalog.compoundSuggestionsEnabled.id, PlektraSettingsCatalog.multiWordSlot2Enabled.id),
            EffectiveContext(isHardwareOnlyMode = true)
        )
        assertEquals(false, inHwOnly[PlektraSettingsCatalog.compoundSuggestionsEnabled.id]!!.effectiveValue)
        assertEquals(false, inHwOnly[PlektraSettingsCatalog.multiWordSlot2Enabled.id]!!.effectiveValue)

        // None of the 4 experimental/suggestion keys should mirror into DirectBoot
        val mirrored = PlektraSettingsCatalog.directBootMirroredStorageKeys()
        assertFalse(mirrored.contains(PlektraSettingsCatalog.compoundSuggestionsEnabled.storageKey))
        assertFalse(mirrored.contains(PlektraSettingsCatalog.compoundAutocorrectEnabled.storageKey))
        assertFalse(mirrored.contains(PlektraSettingsCatalog.neuralLmRerankEnabled.storageKey))
        assertFalse(mirrored.contains(PlektraSettingsCatalog.multiWordSlot2Enabled.storageKey))
    }

    @Test
    fun `neural autocorrection preferences preserve explicit choices across build defaults`() {
        val prefs = TrackingSharedPreferences()
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.getSharedPreferences("plektra_prefs", Context.MODE_PRIVATE)).thenReturn(prefs)
        val defaults = BuildConfig.RELEASE_CHANNEL == "nightly" && !BuildConfig.IS_FDROID_BUILD
        assertEquals(defaults, SettingsManager.getCompoundAutocorrectEnabled(context))
        assertEquals(defaults, SettingsManager.getNeuralLmRerankEnabled(context))
        for (explicit in listOf(false, true)) {
            prefs.values[PlektraSettingsCatalog.compoundAutocorrectEnabled.storageKey] = explicit
            prefs.values[PlektraSettingsCatalog.neuralLmRerankEnabled.storageKey] = explicit
            val engine = newEngine(prefs.values)
            assertEquals(explicit, SettingsManager.getCompoundAutocorrectEnabled(context))
            assertEquals(explicit, SettingsManager.getNeuralLmRerankEnabled(context))
            assertEquals(explicit, engine.get(PlektraSettingsCatalog.compoundAutocorrectEnabled))
            assertEquals(explicit, engine.get(PlektraSettingsCatalog.neuralLmRerankEnabled))
        }
    }

    private class TrackingSharedPreferences(
        val values: MutableMap<String, Any?> = mutableMapOf()
    ) : SharedPreferences {
        var getAllCalls: Int = 0

        override fun getAll(): MutableMap<String, *> {
            getAllCalls++
            return HashMap(values)
        }

        override fun getString(key: String?, defValue: String?): String? =
            if (key != null && values.containsKey(key)) values[key] as String? else defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            if (key != null && values.containsKey(key)) values[key] as MutableSet<String>? else defValues

        override fun getInt(key: String?, defValue: Int): Int =
            if (key != null && values.containsKey(key)) values[key] as Int else defValue

        override fun getLong(key: String?, defValue: Long): Long =
            if (key != null && values.containsKey(key)) values[key] as Long else defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            if (key != null && values.containsKey(key)) values[key] as Float else defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            if (key != null && values.containsKey(key)) values[key] as Boolean else defValue

        override fun contains(key: String?): Boolean = key != null && values.containsKey(key)

        override fun edit(): SharedPreferences.Editor =
            throw UnsupportedOperationException("Not needed for read tests")

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
