package rocks.pkb.plektra.inputmethod

import rocks.pkb.plektra.engine.EngineState
import rocks.pkb.plektra.engine.FieldCapabilities
import rocks.pkb.plektra.engine.HardwareDeviceCapabilities
import rocks.pkb.plektra.engine.HardwareDeviceProfile
import rocks.pkb.plektra.ui.surface.CandidateSlotContent
import rocks.pkb.plektra.ui.surface.GeometryEnvironment
import rocks.pkb.plektra.ui.surface.ImePresentationReducer
import rocks.pkb.plektra.ui.surface.SurfaceSettingsSnapshot

/** What the combined keyboard bar row shows between its menu buttons, apart from expansions. */
internal enum class SharedRowContent { SUGGESTIONS, DYNAMIC_VARIATIONS, STATIC_VARIATIONS }

/**
 * Precedence of the combined row, backed by [ImePresentationReducer] so bar slot priority
 * has a single authoritative owner.
 */
internal object SharedRowPriority {
    private val defaultDevice = HardwareDeviceCapabilities(
        profile = HardwareDeviceProfile.GENERIC,
        hasPhysicalKeyboard = true
    )
    private val defaultGeometry = GeometryEnvironment(screenWidthPx = 720, screenHeightPx = 720)

    fun select(
        suggestionsAvailable: Boolean,
        dynamicVariationsAvailable: Boolean,
        variationsFirst: Boolean
    ): SharedRowContent {
        val state = ImePresentationReducer.project(
            engineState = EngineState(
                fieldCapabilities = FieldCapabilities(
                    supportsSuggestions = suggestionsAvailable,
                    supportsVariations = dynamicVariationsAvailable
                )
            ),
            settings = SurfaceSettingsSnapshot(
                suggestionsEnabled = suggestionsAvailable,
                sharedRowVariationsFirst = variationsFirst
            ),
            device = defaultDevice,
            geometry = defaultGeometry,
            suggestions = if (suggestionsAvailable) listOf("s") else emptyList(),
            variations = if (dynamicVariationsAvailable) listOf("v") else emptyList()
        )
        return when (state.candidateSlot) {
            is CandidateSlotContent.Variations -> SharedRowContent.DYNAMIC_VARIATIONS
            is CandidateSlotContent.Suggestions -> SharedRowContent.SUGGESTIONS
            else -> SharedRowContent.STATIC_VARIATIONS
        }
    }
}
