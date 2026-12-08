package rocks.pkb.plektra.settings

import android.content.SharedPreferences
import rocks.pkb.plektra.backup.PreferenceValueType
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Storage abstraction so [SettingsEngine] runs identically on Android
 * ([SharedPreferencesBacking]) and in pure JVM unit tests or desktop tools
 * ([InMemoryKeyValueBacking]).
 */
interface KeyValueBacking {
    fun getRaw(key: String): Any?
    fun getTyped(key: String, valueType: PreferenceValueType): Any? = getRaw(key)
    fun allKeys(): Set<String>
    fun commitBatch(updates: Map<String, Any?>)
}

class InMemoryKeyValueBacking(
    initial: Map<String, Any?> = emptyMap()
) : KeyValueBacking {
    private val map = ConcurrentHashMap<String, Any>()

    init {
        initial.forEach { (k, v) -> if (v != null) map[k] = v }
    }

    override fun getRaw(key: String): Any? = map[key]

    override fun allKeys(): Set<String> = map.keys.toSet()

    override fun commitBatch(updates: Map<String, Any?>) {
        updates.forEach { (k, v) ->
            if (v == null) map.remove(k) else map[k] = v
        }
    }
}

class SharedPreferencesBacking(
    private val prefs: SharedPreferences
) : KeyValueBacking {
    override fun getRaw(key: String): Any? = prefs.all[key]

    override fun getTyped(key: String, valueType: PreferenceValueType): Any? {
        if (!prefs.contains(key)) return null
        return try {
            when (valueType) {
                PreferenceValueType.BOOLEAN -> prefs.getBoolean(key, false)
                PreferenceValueType.INT -> prefs.getInt(key, 0)
                PreferenceValueType.LONG -> prefs.getLong(key, 0L)
                PreferenceValueType.FLOAT -> prefs.getFloat(key, 0f)
                PreferenceValueType.STRING -> prefs.getString(key, null)
                PreferenceValueType.STRING_SET -> prefs.getStringSet(key, null)
            }
        } catch (_: ClassCastException) {
            prefs.all[key]
        }
    }

    override fun allKeys(): Set<String> = prefs.all.keys.toSet()

    override fun commitBatch(updates: Map<String, Any?>) {
        val editor = prefs.edit()
        updates.forEach { (key, value) ->
            when (value) {
                null -> editor.remove(key)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value.mapNotNull { it as? String }.toSet())
                else -> throw IllegalArgumentException("Unsupported SharedPreferences value type for $key: ${value::class.java}")
            }
        }
        editor.apply()
    }
}

data class SettingDescriptor(
    val id: String,
    val storageKey: String,
    val domain: SettingDomain,
    val valueType: String,
    val title: String,
    val summary: String,
    val deepLinkId: String?,
    val syncScope: SyncScope,
    val backupPolicy: BackupPolicy,
    val directBootPolicy: DirectBootPolicy,
    val writeAccess: SettingWriteAccess,
    val allowedValues: Set<Any>? = null,
    val sideEffects: List<String> = emptyList()
)

data class CapabilitySearchResult(
    val query: String,
    val settings: List<SettingDescriptor>,
    val recipes: List<CapabilityRecipe>
)

data class PlannedChange(
    val settingId: String,
    val storageKey: String,
    val before: Any?,
    val after: Any,
    val deepLinkId: String?,
    val effectiveAfter: EffectiveResolution<*>,
    val sideEffects: List<String>
)

data class SettingsPatchPlan(
    val planId: String,
    val expectedRevision: Long,
    val changes: List<PlannedChange>,
    val errors: List<String>,
    val warnings: List<String>
) {
    val isValid: Boolean get() = errors.isEmpty()
}

data class UndoToken(
    val tokenId: String,
    val appliedRevision: Long,
    val previousRawValues: Map<String, Any?>
)

sealed interface ApplyPlanResult {
    data class Applied(
        val newRevision: Long,
        val appliedIds: List<String>,
        val undoToken: UndoToken
    ) : ApplyPlanResult

    data class Rejected(val reason: String) : ApplyPlanResult
}

sealed interface RollbackResult {
    data class Restored(val newRevision: Long, val restoredKeys: List<String>) : RollbackResult
    data class Rejected(val reason: String) : RollbackResult
}

/**
 * Deterministic transactional core for Plektra settings.
 * Implements the 6-method API shared by the UI, Backup/Sync, Direct Boot,
 * and the natural-language assistant harness.
 */
class SettingsEngine(
    val registry: SettingsRegistry,
    private val backing: KeyValueBacking,
    private val onCommit: ((changedSpecs: List<SettingSpec<*>>, newRevision: Long) -> Unit)? = null
) {
    companion object {
        private val DEFAULT_CONTEXT = EffectiveContext()
    }

    private val lock = Any()
    private val revisionCounter = AtomicLong(1L)
    private val pendingPlans = ConcurrentHashMap<String, SettingsPatchPlan>()
    private val undoTokens = ConcurrentHashMap<String, UndoToken>()

    val revision: Long get() = revisionCounter.get()

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(spec: SettingSpec<T>, context: EffectiveContext = DEFAULT_CONTEXT): T {
        val raw = backing.getTyped(spec.storageKey, spec.codec.valueType)
        return spec.codec.fromStorageValue(raw) ?: spec.defaultValue(context)
    }

    fun <T : Any> set(spec: SettingSpec<T>, value: T): Long {
        val validation = spec.validate(value)
        require(validation is ValidationResult.Valid) {
            (validation as ValidationResult.Invalid).message
        }
        synchronized(lock) {
            backing.commitBatch(mapOf(spec.storageKey to spec.codec.toStorageValue(value)))
            val rev = revisionCounter.incrementAndGet()
            onCommit?.invoke(listOf(spec), rev)
            return rev
        }
    }

    fun searchCapabilities(query: String, limit: Int = 12): CapabilitySearchResult {
        val tokens = query.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        val rankedSettings = registry.allSpecs().mapNotNull { spec ->
            val haystack = buildString {
                append(spec.id).append(' ')
                append(spec.storageKey).append(' ')
                append(spec.title).append(' ')
                append(spec.summary).append(' ')
                append(spec.domain.displayName).append(' ')
                append(spec.searchKeywords.joinToString(" "))
            }.lowercase()
            val score = scoreTokens(tokens, haystack, spec.title.lowercase())
            if (tokens.isEmpty() || score > 0) score to spec.toDescriptor() else null
        }.sortedByDescending { it.first }.take(limit).map { it.second }

        val rankedRecipes = registry.allRecipes().mapNotNull { recipe ->
            val haystack = buildString {
                append(recipe.id).append(' ')
                append(recipe.title).append(' ')
                append(recipe.summary).append(' ')
                append(recipe.keywords.joinToString(" "))
            }.lowercase()
            val score = scoreTokens(tokens, haystack, recipe.title.lowercase())
            if (tokens.isEmpty() || score > 0) score to recipe else null
        }.sortedByDescending { it.first }.take(6).map { it.second }

        return CapabilitySearchResult(query = query, settings = rankedSettings, recipes = rankedRecipes)
    }

    fun describe(ids: Collection<String>): List<SettingDescriptor> =
        ids.mapNotNull { registry.findByIdOrKey(it)?.toDescriptor() }

    fun read(
        ids: Collection<String>,
        scopeFilter: SyncScope? = null,
        context: EffectiveContext = EffectiveContext()
    ): Map<String, Any?> {
        val specs = if (ids.isEmpty()) registry.allSpecs() else ids.mapNotNull { registry.findByIdOrKey(it) }
        return specs
            .filter { scopeFilter == null || it.syncScope == scopeFilter }
            .associate { spec -> spec.id to get(spec, context) }
    }

    fun explainEffective(
        ids: Collection<String>,
        context: EffectiveContext = EffectiveContext()
    ): Map<String, EffectiveResolution<*>> {
        val specs = if (ids.isEmpty()) registry.allSpecs() else ids.mapNotNull { registry.findByIdOrKey(it) }
        return specs.associate { spec -> spec.id to resolveEffectiveUntyped(spec, context) }
    }

    fun planPatch(
        changes: Map<String, Any?>,
        expectedRevision: Long = revision,
        context: EffectiveContext = EffectiveContext(),
        allowUserOnly: Boolean = false
    ): SettingsPatchPlan {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val planned = mutableListOf<PlannedChange>()

        if (expectedRevision != revision) {
            errors += "Revision mismatch: expected $expectedRevision, current is $revision"
        }

        val seenStorageKeys = mutableSetOf<String>()

        changes.forEach { (idOrKey, rawNewValue) ->
            val spec = registry.findByIdOrKey(idOrKey)
            if (spec == null) {
                errors += "Unknown setting '$idOrKey'"
                return@forEach
            }
            if (!seenStorageKeys.add(spec.storageKey)) {
                errors += "Duplicate setting target for storage key '${spec.storageKey}' (via '$idOrKey')"
                return@forEach
            }
            if (spec.writeAccess == SettingWriteAccess.USER_ONLY && !allowUserOnly) {
                errors += "Setting '${spec.id}' is user-only and cannot be modified via API"
                return@forEach
            }
            if (spec.writeAccess == SettingWriteAccess.FIRMWARE_PLANNED) {
                errors += "Setting '${spec.id}' requires a dedicated hardware/firmware write plan"
                return@forEach
            }
            val result = validateAndPlanChange(spec, rawNewValue, context)
            if (result.error != null) {
                errors += result.error
            } else if (result.change != null) {
                planned += result.change
                if (!result.change.effectiveAfter.isEffective && result.change.effectiveAfter.reason != null) {
                    warnings += "${spec.id}: ${result.change.effectiveAfter.reason}"
                }
            }
        }

        val plan = SettingsPatchPlan(
            planId = UUID.randomUUID().toString(),
            expectedRevision = expectedRevision,
            changes = planned,
            errors = errors,
            warnings = warnings
        )
        if (plan.isValid) {
            pendingPlans[plan.planId] = plan
        }
        return plan
    }

    fun applyPlan(planId: String): ApplyPlanResult {
        synchronized(lock) {
            val plan = pendingPlans.remove(planId)
                ?: return ApplyPlanResult.Rejected("Unknown or already-applied plan '$planId'")
            if (!plan.isValid) {
                return ApplyPlanResult.Rejected("Plan contains validation errors: ${plan.errors.joinToString("; ")}")
            }
            if (plan.expectedRevision != revision) {
                return ApplyPlanResult.Rejected(
                    "Stale plan: expected revision ${plan.expectedRevision}, current is $revision"
                )
            }
            val previousRaw = mutableMapOf<String, Any?>()
            val batch = mutableMapOf<String, Any?>()
            val changedSpecs = mutableListOf<SettingSpec<*>>()

            plan.changes.forEach { ch ->
                val spec = registry.findByIdOrKey(ch.settingId)
                    ?: return ApplyPlanResult.Rejected("Setting '${ch.settingId}' disappeared from registry")
                previousRaw[ch.storageKey] = backing.getRaw(ch.storageKey)
                batch[ch.storageKey] = toStorageUntyped(spec, ch.after)
                changedSpecs += spec
            }

            backing.commitBatch(batch)
            val newRev = revisionCounter.incrementAndGet()
            val token = UndoToken(
                tokenId = UUID.randomUUID().toString(),
                appliedRevision = newRev,
                previousRawValues = previousRaw
            )
            undoTokens[token.tokenId] = token
            onCommit?.invoke(changedSpecs, newRev)
            return ApplyPlanResult.Applied(
                newRevision = newRev,
                appliedIds = plan.changes.map { it.settingId },
                undoToken = token
            )
        }
    }

    fun rollback(tokenId: String): RollbackResult {
        synchronized(lock) {
            val token = undoTokens[tokenId]
                ?: return RollbackResult.Rejected("Unknown or already-used undo token '$tokenId'")
            if (token.appliedRevision != revision) {
                return RollbackResult.Rejected(
                    "Stale rollback token: applied at revision ${token.appliedRevision}, current revision is $revision"
                )
            }
            undoTokens.remove(tokenId)
            backing.commitBatch(token.previousRawValues)
            val newRev = revisionCounter.incrementAndGet()
            val specs = token.previousRawValues.keys.mapNotNull { registry.findByIdOrKey(it) }
            onCommit?.invoke(specs, newRev)
            return RollbackResult.Restored(
                newRevision = newRev,
                restoredKeys = token.previousRawValues.keys.toList()
            )
        }
    }

    private data class PlanAttempt(val change: PlannedChange? = null, val error: String? = null)

    private fun <T : Any> validateAndPlanChange(
        spec: SettingSpec<T>,
        rawNewValue: Any?,
        context: EffectiveContext
    ): PlanAttempt {
        val typed = spec.codec.coerce(rawNewValue)
            ?: return PlanAttempt(error = "Invalid type for '${spec.id}': expected ${spec.codec.valueType.name.lowercase()}")
        val validation = spec.validate(typed)
        if (validation is ValidationResult.Invalid) {
            return PlanAttempt(error = "Invalid value for '${spec.id}': ${validation.message}")
        }
        val before = get(spec, context)
        val effectiveAfter = spec.effectivenessResolver(typed, context)
        return PlanAttempt(
            change = PlannedChange(
                settingId = spec.id,
                storageKey = spec.storageKey,
                before = before,
                after = typed,
                deepLinkId = spec.deepLinkId,
                effectiveAfter = effectiveAfter,
                sideEffects = spec.sideEffects
            )
        )
    }

    private fun <T : Any> resolveEffectiveUntyped(
        spec: SettingSpec<T>,
        context: EffectiveContext
    ): EffectiveResolution<T> {
        val stored = get(spec, context)
        return spec.effectivenessResolver(stored, context)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> toStorageUntyped(spec: SettingSpec<T>, value: Any): Any =
        spec.codec.toStorageValue(value as T)

    private fun SettingSpec<*>.toDescriptor(): SettingDescriptor = SettingDescriptor(
        id = id,
        storageKey = storageKey,
        domain = domain,
        valueType = codec.valueType.name.lowercase(),
        title = title,
        summary = summary,
        deepLinkId = deepLinkId,
        syncScope = syncScope,
        backupPolicy = backupPolicy,
        directBootPolicy = directBootPolicy,
        writeAccess = writeAccess,
        allowedValues = allowedValues?.map { it as Any }?.toSet(),
        sideEffects = sideEffects
    )

    private fun scoreTokens(tokens: List<String>, haystack: String, titleLower: String): Int {
        if (tokens.isEmpty()) return 1
        var score = 0
        for (t in tokens) {
            if (titleLower.contains(t)) score += 3
            else if (haystack.contains(t)) score += 1
        }
        return score
    }
}
