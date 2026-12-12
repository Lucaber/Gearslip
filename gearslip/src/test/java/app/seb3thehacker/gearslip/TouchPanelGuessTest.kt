package app.seb3thehacker.gearslip

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a tap gives away a car that reports in its own panel's size. */
class TouchPanelGuessTest {

    // A 1920x1080 frame with 129 px bands above and below: a 1920x822 picture.
    private val visible = 1920 to 822
    private val margins = Insets(top = 129, bottom = 129)

    @Test
    fun `a tap on the band below the picture is not a panel-sized car`() {
        // Logged on a drive: this tap switched scaling on, and the nav bar stopped answering.
        assertFalse(pastWhatTheCarShows(860, 841, visible, margins))
        assertFalse(pastWhatTheCarShows(860, 950, visible, margins))
    }

    @Test
    fun `a tap past the band gives a panel-sized car away`() {
        assertTrue(pastWhatTheCarShows(860, 951, visible, margins))
        assertTrue(pastWhatTheCarShows(1920, 400, visible, margins))
    }

    @Test
    fun `without margins the picture's own edge still counts`() {
        // A 1920-wide panel over a 1280x720 picture.
        assertTrue(pastWhatTheCarShows(1500, 300, 1280 to 720, Insets()))
        assertFalse(pastWhatTheCarShows(1279, 719, 1280 to 720, Insets()))
    }
}
