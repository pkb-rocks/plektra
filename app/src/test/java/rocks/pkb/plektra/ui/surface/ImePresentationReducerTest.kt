package rocks.pkb.plektra.ui.surface

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import rocks.pkb.plektra.engine.ActiveLayer
import rocks.pkb.plektra.engine.EngineState
import rocks.pkb.plektra.engine.FieldCapabilities
import rocks.pkb.plektra.engine.HardwareAdapterRegistry
import rocks.pkb.plektra.engine.HardwareDeviceProfile

class ImePresentationReducerTest {

    private val titan2Elite = HardwareAdapterRegistry()
        .adapterFor(HardwareDeviceProfile.UNIHERTZ_TITAN2_ELITE)
        .capabilities
    private val roundedGeometry = GeometryEnvironment(
        screenWidthPx = 720,
        screenHeightPx = 720,
        bottomLeftCornerRadiusPx = 48,
        bottomRightCornerRadiusPx = 48
    )

    @Test
    fun `disabled suggestions never overwrite character variations (fixes #198)`() {
        val state = ImePresentationReducer.project(
            engineState = EngineState(fieldCapabilities = FieldCapabilities(supportsSuggestions = true, supportsVariations = true)),
            settings = SurfaceSettingsSnapshot(suggestionsEnabled = false),
            device = titan2Elite,
            geometry = roundedGeometry,
            suggestions = listOf("hello", "help"),
            variations = listOf("ä", "ö", "ü")
        )
        assertEquals(CandidateSlotContent.Variations(listOf("ä", "ö", "ü")), state.candidateSlot)
    }

    @Test
    fun `slim mode switch preserves globe preference and avoids duplicate rows`() {
        val normal = ImePresentationReducer.project(
            engineState = EngineState(),
            settings = SurfaceSettingsSnapshot(slimMode = false, showGlobeButton = false),
            device = titan2Elite,
            geometry = roundedGeometry,
            suggestions = listOf("test")
        )
        val slim = ImePresentationReducer.project(
            engineState = EngineState(),
            settings = SurfaceSettingsSnapshot(slimMode = true, showGlobeButton = false),
            device = titan2Elite,
            geometry = roundedGeometry,
            suggestions = listOf("test")
        )
        assertEquals(BarDensity.NORMAL, normal.density)
        assertEquals(BarDensity.SLIM, slim.density)
        assertFalse(normal.showGlobeButton)
        assertFalse(slim.showGlobeButton)
        assertEquals(SurfaceVisibility.BAR_ONLY, slim.visibility)
    }

    @Test
    fun `hardware-only mode hides all surfaces and keeps caret badge active (fixes #228)`() {
        val hidden = ImePresentationReducer.project(
            engineState = EngineState(),
            settings = SurfaceSettingsSnapshot(hardwareOnlyMode = true, showCaretBadge = true),
            device = titan2Elite,
            geometry = roundedGeometry,
            suggestions = listOf("hello")
        )
        assertEquals(SurfaceVisibility.HIDDEN_HARDWARE_ONLY, hidden.visibility)
        assertFalse(hidden.showActionRow)
        assertEquals(CandidateSlotContent.Empty, hidden.candidateSlot)
        assertEquals(ContentPanel.NONE, hidden.contentPanel)
        assertTrue(hidden.indicators.showCaretBadge)
        assertTrue(hidden.indicators.requestHideImeCaptionBar)
    }

    @Test
    fun `rounded corner strategy activates only on capable rounded panels`() {
        val rounded = ImePresentationReducer.project(
            engineState = EngineState(),
            settings = SurfaceSettingsSnapshot(),
            device = titan2Elite,
            geometry = roundedGeometry
        )
        val flat = ImePresentationReducer.project(
            engineState = EngineState(),
            settings = SurfaceSettingsSnapshot(),
            device = titan2Elite,
            geometry = roundedGeometry.copy(bottomLeftCornerRadiusPx = 0, bottomRightCornerRadiusPx = 0)
        )
        assertEquals(BarGeometryStrategy.ROUNDED_CORNERS, rounded.geometryStrategy)
        assertEquals(BarGeometryStrategy.FLAT, flat.geometryStrategy)
    }

    @Test
    fun `sharedRowVariationsFirst respects supportsVariations field restriction`() {
        val state = ImePresentationReducer.project(
            engineState = EngineState(fieldCapabilities = FieldCapabilities(supportsVariations = false, supportsSuggestions = true)),
            settings = SurfaceSettingsSnapshot(sharedRowVariationsFirst = true, suggestionsEnabled = true),
            device = titan2Elite,
            geometry = roundedGeometry,
            suggestions = listOf("hello"),
            variations = listOf("ä", "ö")
        )
        assertEquals(CandidateSlotContent.Suggestions(listOf("hello")), state.candidateSlot)
    }

    @Test
    fun `latched nav mode collapses all surfaces and forces flat geometry`() {
        val collapsed = ImePresentationReducer.project(
            engineState = EngineState(navModeLatched = true),
            settings = SurfaceSettingsSnapshot(
                showGlobeButton = true,
                showLedRail = true
            ),
            device = titan2Elite,
            geometry = roundedGeometry,
            suggestions = listOf("hello")
        )
        assertEquals(SurfaceVisibility.HIDDEN_HARDWARE_ONLY, collapsed.visibility)
        assertEquals(BarGeometryStrategy.FLAT, collapsed.geometryStrategy)
        assertFalse(collapsed.showGlobeButton)
        assertFalse(collapsed.showActionRow)
        assertFalse(collapsed.indicators.showLedRail)
        assertEquals(ContentPanel.NONE, collapsed.contentPanel)
    }

    @Test
    fun `slim mode switch preserves enabled globe button`() {
        val normal = ImePresentationReducer.project(
            engineState = EngineState(),
            settings = SurfaceSettingsSnapshot(slimMode = false, showGlobeButton = true),
            device = titan2Elite,
            geometry = roundedGeometry
        )
        val slim = ImePresentationReducer.project(
            engineState = EngineState(),
            settings = SurfaceSettingsSnapshot(slimMode = true, showGlobeButton = true),
            device = titan2Elite,
            geometry = roundedGeometry
        )
        assertEquals(BarDensity.NORMAL, normal.density)
        assertEquals(BarDensity.SLIM, slim.density)
        assertTrue(normal.showGlobeButton)
        assertTrue(slim.showGlobeButton)
    }

    @Test
    fun `symbol pages layer projects to SYM_GRID panel`() {
        val state = ImePresentationReducer.project(
            engineState = EngineState(activeLayer = ActiveLayer.SYMBOL_PAGES),
            settings = SurfaceSettingsSnapshot(),
            device = titan2Elite,
            geometry = roundedGeometry
        )
        assertEquals(ContentPanel.SYM_GRID, state.contentPanel)
        assertEquals(SurfaceVisibility.BAR_AND_PANEL, state.visibility)
        assertTrue(state.indicators.symActive)
    }
}
