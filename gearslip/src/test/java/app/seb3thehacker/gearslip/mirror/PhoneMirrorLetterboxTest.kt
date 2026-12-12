package app.seb3thehacker.gearslip.mirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Car taps mapped onto a mirrored phone: an Xperia 1 III (1644x3840) in a 1920x1080 car frame. */
class PhoneMirrorLetterboxTest {

    private fun map(phoneW: Float, phoneH: Float, x: Float, y: Float) =
        PhoneMirror.letterbox(1920, 1080, phoneW, phoneH, x, y)

    @Test
    fun `a tap in a landscape phone's picture reaches the phone`() {
        // Taps logged on a real drive, each of which ended the mirror while the phone lay in landscape.
        for ((x, y) in listOf(1626f to 666f, 1301f to 678f, 1573f to 537f)) {
            assertNotNull("($x,$y)", map(3840f, 1644f, x, y))
        }
    }

    @Test
    fun `the same taps miss a portrait phone's narrow picture`() {
        // What the stale portrait size made of them: padding, so the mirror stopped.
        for ((x, y) in listOf(1626f to 666f, 1301f to 678f, 1573f to 537f)) {
            assertNull("($x,$y)", map(1644f, 3840f, x, y))
        }
    }

    @Test
    fun `landscape scales by half and skips the bars above and below`() {
        // 3840x1644 at half size is 1920x822, centred with 129px bars top and bottom.
        val (px, py) = map(3840f, 1644f, 960f, 129f + 411f)!!
        assertEquals(1920f, px, 0.01f)
        assertEquals(822f, py, 0.01f)
        assertNull(map(3840f, 1644f, 960f, 100f))
        assertNull(map(3840f, 1644f, 960f, 1000f))
    }

    @Test
    fun `a second finger on the bars is held at the screen's edge`() {
        // Above the landscape picture, which starts at y=129: pinned to the top row, x kept.
        val (px, py) = PhoneMirror.letterbox(1920, 1080, 3840f, 1644f, 960f, 40f, clamp = true)!!
        assertEquals(1920f, px, 0.01f)
        assertEquals(0f, py, 0.01f)
        // Below it: the bottom row.
        val (_, bottom) = PhoneMirror.letterbox(1920, 1080, 3840f, 1644f, 960f, 1070f, clamp = true)!!
        assertEquals(1643f, bottom, 0.01f)
    }

    @Test
    fun `nothing maps before the mirror has a frame`() {
        assertNull(PhoneMirror.letterbox(0, 0, 3840f, 1644f, 10f, 10f))
    }
}
