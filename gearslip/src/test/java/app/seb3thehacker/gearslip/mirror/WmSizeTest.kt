package app.seb3thehacker.gearslip.mirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** `wm size` for the mirror panel: an Xperia 1 III (1644x3840, natural portrait). */
class WmSizeTest {

    @Test
    fun `reads the physical size alone`() {
        val sizes = WmSize.parse("Physical size: 1644x3840\n")!!
        assertEquals(1644 to 3840, sizes.physical)
        assertNull(sizes.override)
        assertEquals(1644 to 3840, sizes.current)
    }

    @Test
    fun `reads an override next to it`() {
        val sizes = WmSize.parse("Physical size: 1644x3840\nOverride size: 1096x2560\n")!!
        assertEquals(1096 to 2560, sizes.override)
        assertEquals(1096 to 2560, sizes.current)
    }

    @Test
    fun `nothing to read is null`() {
        assertNull(WmSize.parse("Error: no shell\n"))
    }

    @Test
    fun `a panel narrower than the phone shortens the long side`() {
        // 1700x822 is about 2.07:1, the phone 2.34:1.
        val (w, h) = WmSize.fitted(1644 to 3840, 1700, 822)
        assertEquals(1644, w)
        assertEquals(3400, h)
        assertEquals(0, h % 2)
    }

    @Test
    fun `a panel wider than the phone shortens the short side`() {
        // 1920x720 is 2.67:1.
        val (w, h) = WmSize.fitted(1644 to 3840, 1920, 720)
        assertEquals(1440, w)
        assertEquals(3840, h)
    }

    @Test
    fun `a portrait panel gives the same shape`() {
        assertEquals(WmSize.fitted(1644 to 3840, 1700, 822), WmSize.fitted(1644 to 3840, 822, 1700))
    }

    @Test
    fun `a screen that is landscape by nature keeps that order`() {
        assertEquals(3400 to 1644, WmSize.fitted(3840 to 1644, 1700, 822))
    }

    @Test
    fun `a landscape panel turns an upright phone by 90 degrees`() {
        assertEquals(1, WmSize.rotationFor(1644 to 3840, 1700, 822))
    }

    @Test
    fun `a portrait panel leaves an upright phone upright`() {
        assertEquals(0, WmSize.rotationFor(1644 to 3840, 822, 1700))
    }

    @Test
    fun `a screen that is landscape by nature stays unturned for a landscape panel`() {
        assertEquals(0, WmSize.rotationFor(3840 to 1644, 1700, 822))
    }

    @Test
    fun `an unknown screen is taken for a phone`() {
        assertEquals(1, WmSize.rotationFor(null, 1700, 822))
    }

    @Test
    fun `a panel of the phone's own shape changes nothing`() {
        assertEquals(1644 to 3840, WmSize.fitted(1644 to 3840, 3840, 1644))
    }
}
