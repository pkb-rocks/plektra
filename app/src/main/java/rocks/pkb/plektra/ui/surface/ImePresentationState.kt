package rocks.pkb.plektra.ui.surface

import rocks.pkb.plektra.engine.ActiveLayer
import rocks.pkb.plektra.engine.EngineState
import rocks.pkb.plektra.engine.HardwareDeviceCapabilities
import rocks.pkb.plektra.engine.ModifierState

enum class SurfaceVisibility {
    HIDDEN_HARDWARE_ONLY,
    BAR_ONLY,
    BAR_AND_PANEL,
    SOFT_KEYBOARD
}

enum class BarGeometryStrategy {
    FLAT,
    ROUNDED_CORNERS
}

enum class BarDensity {
    NORMAL,
    SLIM
}

/**
 * Single authoritative slot for the middle candidate strip.
 * Guarantees suggestions, variations, expansion, and speech preview never stack twice (#8)
 * and disabled suggestions never overwrite variations (#198).
 */
sealed interface CandidateSlotContent {
    data object Empty : CandidateSlotContent
    data class Suggestions(val words: List<String>) : CandidateSlotContent
    data class Variations(val characters: List<String>) : CandidateSlotContent
    data class Expansion(val matches: List<String>) : CandidateSlotContent
    data class SpeechPreview(val liveText: String) : CandidateSlotContent
}

enum class ContentPanel {
    NONE,
    SOFT_KEYBOARD,
    SYM_GRID,
    EMOJI_PICKER,
    CLIPBOARD_HISTORY
}

data class GeometryEnvironment(
    val screenWidthPx: Int,
    val screenHeightPx: Int,
    val bottomLeftCornerRadiusPx: Int = 0,
    val bottomRightCornerRadiusPx: Int = 0,
    val imeCaptionBarInsetPx: Int = 0,
    val hasHorizontalFoldHinge: Boolean = false,
    val preferredStrategy: BarGeometryStrategy = BarGeometryStrategy.FLAT
)

data class IndicatorProjection(
    val shift: ModifierState,
    val alt: ModifierState,
    val ctrl: ModifierState,
    val symActive: Boolean,
    val showLedRail: Boolean,
    val showCaretBadge: Boolean,
    val requestHideImeCaptionBar: Boolean
)

data class SurfaceSettingsSnapshot(
    val hardwareOnlyMode: Boolean = false,
    val hideImeCaptionBar: Boolean = false,
    val slimMode: Boolean = false,
    val sharedRowVariationsFirst: Boolean = false,
    val suggestionsEnabled: Boolean = true,
    val showGlobeButton: Boolean = true,
    val showLedRail: Boolean = true,
    val showCaretBadge: Boolean = false
)

/**
 * Complete, immutable presentation state rendered by [ImeSurfaceHost].
 * Views render this snapshot and emit user intents — they never read SettingsManager
 * or hold an InputConnection directly.
 */
data class ImePresentationState(
    val visibility: SurfaceVisibility,
    val geometryStrategy: BarGeometryStrategy,
    val density: BarDensity,
    val showActionRow: Boolean,
    val showGlobeButton: Boolean,
    val candidateSlot: CandidateSlotContent,
    val contentPanel: ContentPanel,
    val indicators: IndicatorProjection
)

/**
 * Pure reducer that projects [EngineState] + [SurfaceSettingsSnapshot] + [GeometryEnvironment]
 * into [ImePresentationState].
 */
object ImePresentationReducer {

    fun project(
        engineState: EngineState,
        settings: SurfaceSettingsSnapshot,
        device: HardwareDeviceCapabilities,
        geometry: GeometryEnvironment,
        suggestions: List<String> = emptyList(),
        variations: List<String> = emptyList(),
        expansionMatches: List<String> = emptyList(),
        speechPreview: String? = null,
        softwareKeyboardVisible: Boolean = !device.hasPhysicalKeyboard
    ): ImePresentationState {
        val collapsed = (settings.hardwareOnlyMode && device.hasPhysicalKeyboard) || engineState.navModeLatched
        val indicators = IndicatorProjection(
            shift = engineState.shift,
            alt = engineState.alt,
            ctrl = engineState.ctrl,
            symActive = engineState.activeLayer != ActiveLayer.BASE,
            showLedRail = !settings.hardwareOnlyMode && !engineState.navModeLatched && settings.showLedRail,
            showCaretBadge = settings.showCaretBadge,
            requestHideImeCaptionBar = settings.hideImeCaptionBar || settings.hardwareOnlyMode
        )

        // Global hardware-only mode (#228) and latched nav mode hide all Plektra IME surfaces.
        if (collapsed) {
            return ImePresentationState(
                visibility = SurfaceVisibility.HIDDEN_HARDWARE_ONLY,
                geometryStrategy = BarGeometryStrategy.FLAT,
                density = BarDensity.SLIM,
                showActionRow = false,
                showGlobeButton = false,
                candidateSlot = CandidateSlotContent.Empty,
                contentPanel = ContentPanel.NONE,
                indicators = indicators
            )
        }

        val activePanel = when {
            engineState.activeLayer == ActiveLayer.DEVICE_SYM ||
                engineState.activeLayer == ActiveLayer.SYMBOL_PAGES -> ContentPanel.SYM_GRID
            engineState.activeLayer == ActiveLayer.EMOJI_PAGES -> ContentPanel.EMOJI_PICKER
            engineState.activeLayer == ActiveLayer.CLIPBOARD -> ContentPanel.CLIPBOARD_HISTORY
            softwareKeyboardVisible -> ContentPanel.SOFT_KEYBOARD
            else -> ContentPanel.NONE
        }

        val visibility = when (activePanel) {
            ContentPanel.NONE -> SurfaceVisibility.BAR_ONLY
            ContentPanel.SOFT_KEYBOARD -> SurfaceVisibility.SOFT_KEYBOARD
            else -> SurfaceVisibility.BAR_AND_PANEL
        }

        // Effective suggestions check prevents disabled/restricted suggestions from overwriting variations (#198)
        val suggestionsAllowed = settings.suggestionsEnabled &&
            !engineState.fieldCapabilities.isPasswordOrRestricted &&
            !engineState.fieldCapabilities.isRawModeApp &&
            engineState.fieldCapabilities.supportsSuggestions

        val candidateSlot = when {
            !speechPreview.isNullOrBlank() -> CandidateSlotContent.SpeechPreview(speechPreview)
            expansionMatches.isNotEmpty() -> CandidateSlotContent.Expansion(expansionMatches)
            settings.sharedRowVariationsFirst &&
                variations.isNotEmpty() &&
                engineState.fieldCapabilities.supportsVariations ->
                CandidateSlotContent.Variations(variations)
            suggestionsAllowed && suggestions.isNotEmpty() ->
                CandidateSlotContent.Suggestions(suggestions)
            variations.isNotEmpty() && engineState.fieldCapabilities.supportsVariations ->
                CandidateSlotContent.Variations(variations)
            else -> CandidateSlotContent.Empty
        }

        val strategy = if (
            device.hasRoundedBottomCorners &&
            (geometry.bottomLeftCornerRadiusPx > 0 || geometry.bottomRightCornerRadiusPx > 0)
        ) {
            BarGeometryStrategy.ROUNDED_CORNERS
        } else {
            BarGeometryStrategy.FLAT
        }

        // Single row density & globe preference always honored on slim switches
        return ImePresentationState(
            visibility = visibility,
            geometryStrategy = strategy,
            density = if (settings.slimMode) BarDensity.SLIM else BarDensity.NORMAL,
            showActionRow = true,
            showGlobeButton = settings.showGlobeButton,
            candidateSlot = candidateSlot,
            contentPanel = activePanel,
            indicators = indicators
        )
    }
}

/**
 * Contract for the unified IME view host that renders [ImePresentationState]
 * across fixed slots without rebuilding or re-ordering child views ad hoc.
 */
interface ImeSurfaceHost {
    fun render(state: ImePresentationState, geometry: GeometryEnvironment)
}
