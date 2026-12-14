package app.seb3thehacker.gearslip.mirror

import app.seb3thehacker.gearslip.TouchPoint
import app.seb3thehacker.gearslip.mirror.InjectedGesture.Companion.CANCEL
import app.seb3thehacker.gearslip.mirror.InjectedGesture.Companion.DOWN
import app.seb3thehacker.gearslip.mirror.InjectedGesture.Companion.MOVE
import app.seb3thehacker.gearslip.mirror.InjectedGesture.Companion.POINTER_DOWN
import app.seb3thehacker.gearslip.mirror.InjectedGesture.Companion.POINTER_UP
import app.seb3thehacker.gearslip.mirror.InjectedGesture.Companion.UP
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Every sequence the phone gets must be one Android's check on injected touches accepts: a DOWN
 * with nothing down, each POINTER_DOWN adding a finger not down, every other event naming exactly
 * the fingers down, and each gesture closed by UP or CANCEL.
 */
class InjectedGestureTest {

    private fun p(id: Int, x: Float = 10f * id, y: Float = 0f) = TouchPoint(id, x, y)

    /** Replays [events] as Android would, failing on the first one it would refuse. */
    private fun assertAccepted(events: List<InjectedGesture.Event>, endsUp: Boolean = true) {
        val down = mutableSetOf<Int>()
        for ((i, e) in events.withIndex()) {
            val ids = e.points.map { it.id }.toSet()
            val subject = e.points[e.actionIndex].id
            val what = "event $i: ${e.action} ids=$ids index=${e.actionIndex}, down=$down"
            when (e.action) {
                DOWN -> {
                    assert(down.isEmpty()) { what }
                    assertEquals(what, 1, e.points.size)
                    down += subject
                }
                POINTER_DOWN -> {
                    assert(subject !in down) { what }
                    assertEquals(what, down + subject, ids)
                    down += subject
                }
                MOVE -> assertEquals(what, down, ids)
                POINTER_UP -> {
                    assertEquals(what, down, ids)
                    assert(down.size > 1) { what }
                    down -= subject
                }
                UP -> {
                    assertEquals(what, setOf(subject), down)
                    assertEquals(what, down, ids)
                    down.clear()
                }
                CANCEL -> {
                    assertEquals(what, down, ids)
                    down.clear()
                }
            }
        }
        if (endsUp) assert(down.isEmpty()) { "fingers left down: $down" }
    }

    private fun InjectedGesture.feed(vararg touches: Triple<Int, Int, List<TouchPoint>>) =
        touches.flatMap { (action, index, points) -> next(action, index, points) }

    @Test
    fun `a well-formed two-finger gesture passes through unchanged`() {
        val g = InjectedGesture()
        val out = g.feed(
            Triple(DOWN, 0, listOf(p(0))),
            Triple(POINTER_DOWN, 1, listOf(p(0), p(1))),
            Triple(MOVE, 0, listOf(p(0, 5f), p(1, 15f))),
            Triple(POINTER_UP, 1, listOf(p(0, 5f), p(1, 15f))),
            Triple(UP, 0, listOf(p(0, 5f))),
        )
        assertEquals(listOf(DOWN, POINTER_DOWN, MOVE, POINTER_UP, UP), out.map { it.action })
        assertAccepted(out)
    }

    @Test
    fun `the VW's five-finger tap, lifted with a one-finger UP, leaves no finger down`() {
        // From the log: two fingers reported, then UP with one pointer, then the next tap.
        val g = InjectedGesture()
        val out = g.feed(
            Triple(DOWN, 0, listOf(p(0))),
            Triple(POINTER_DOWN, 1, listOf(p(0), p(1))),
            Triple(UP, 0, listOf(p(0))),
            Triple(DOWN, 0, listOf(p(0))),
            Triple(UP, 0, listOf(p(0))),
        )
        assertAccepted(out)
        assertFalse(g.active)
    }

    @Test
    fun `an UP that names the second finger lifts both`() {
        val g = InjectedGesture()
        val out = g.feed(
            Triple(DOWN, 0, listOf(p(0))),
            Triple(POINTER_DOWN, 1, listOf(p(0), p(1))),
            Triple(UP, 0, listOf(p(1))),
        )
        assertAccepted(out)
    }

    @Test
    fun `a new DOWN while a gesture is open cancels it first`() {
        val g = InjectedGesture()
        val out = g.feed(
            Triple(DOWN, 0, listOf(p(0))),
            Triple(POINTER_DOWN, 1, listOf(p(0), p(1))),
            Triple(DOWN, 0, listOf(p(0))),
            Triple(UP, 0, listOf(p(0))),
        )
        assertEquals(CANCEL, out[2].action)
        assertAccepted(out)
    }

    @Test
    fun `a DOWN reporting two fingers presses them one at a time`() {
        val out = InjectedGesture().feed(
            Triple(DOWN, 0, listOf(p(0), p(1))),
            Triple(UP, 0, listOf(p(0))),
        )
        assertAccepted(out)
    }

    @Test
    fun `a move that drops a finger lifts it before moving the rest`() {
        val out = InjectedGesture().feed(
            Triple(DOWN, 0, listOf(p(0))),
            Triple(POINTER_DOWN, 1, listOf(p(0), p(1))),
            Triple(MOVE, 0, listOf(p(0, 3f))),
            Triple(UP, 0, listOf(p(0, 3f))),
        )
        assertEquals(listOf(DOWN, POINTER_DOWN, POINTER_UP, MOVE, UP), out.map { it.action })
        assertAccepted(out)
    }

    @Test
    fun `a gesture that starts with a move or a bare UP still makes sense`() {
        assertAccepted(InjectedGesture().feed(Triple(MOVE, 0, listOf(p(0))), Triple(UP, 0, listOf(p(0)))))
        assertAccepted(InjectedGesture().feed(Triple(UP, 0, listOf(p(0)))))
        assertAccepted(InjectedGesture().feed(Triple(POINTER_UP, 0, listOf(p(0)))))
    }

    @Test
    fun `cancel names exactly the fingers down, then nothing is`() {
        val g = InjectedGesture()
        val out = g.feed(Triple(DOWN, 0, listOf(p(0))), Triple(POINTER_DOWN, 1, listOf(p(0), p(1)))).toMutableList()
        out += g.cancel()!!
        assertAccepted(out)
        assertNull(g.cancel())
    }

    @Test
    fun `a CANCEL with nothing down sends nothing`() {
        assertEquals(emptyList<InjectedGesture.Event>(), InjectedGesture().next(CANCEL, 0, listOf(p(0))))
    }
}
