package rocks.pkb.plektra

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The status band over the scrolling home content: invisible at rest, opaque once scrolled. */
class HomeStatusBandTest {
    @Test
    fun theBandTurnsOpaqueWithinAQuarterStatusBarOfScrolling() {
        assertEquals(0f, homeStatusBandLook(0, 124, onDarkHeader = true).alpha)
        assertEquals(0.5f, homeStatusBandLook(15, 124, onDarkHeader = true).alpha, 0.02f)
        // A page that scrolls only about 100 px still ends with a fully opaque band.
        assertEquals(1f, homeStatusBandLook(31, 124, onDarkHeader = true).alpha)
        assertEquals(1f, homeStatusBandLook(900, 124, onDarkHeader = false).alpha)
    }

    @Test
    fun theBandContinuesTheHeaderUntilItLeavesThenThePage() {
        assertTrue(homeStatusBandLook(200, 124, onDarkHeader = true).headerBehind)
        assertFalse(homeStatusBandLook(600, 124, onDarkHeader = false).headerBehind)
    }

    @Test
    fun withoutAStatusBarThereIsNoBand() {
        assertEquals(0f, homeStatusBandLook(300, 0, onDarkHeader = true).alpha)
    }
}
