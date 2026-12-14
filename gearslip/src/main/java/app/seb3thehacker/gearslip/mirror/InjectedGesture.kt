package app.seb3thehacker.gearslip.mirror

import app.seb3thehacker.gearslip.TouchPoint

/**
 * Keeps the touches injected onto the phone's own screen a gesture Android accepts.
 *
 * Android checks injected touches against the fingers it believes are down, and refuses any
 * event that doesn't fit: an UP while two fingers are down, a DOWN while one still is. Worse, a
 * refused UP leaves those fingers down for good. Android keeps that state for the phone's whole
 * uptime, so every later injected touch was refused too, across reconnects, until a reboot. A
 * VW head unit did it with a five-finger tap: it reported two fingers, then lifted with a one-finger
 * UP and never lifted the second.
 *
 * So this tracks which fingers the phone has down and turns whatever the car sends into events
 * that fit: a finger the car forgot is lifted, a finger it never pressed is pressed, a new gesture
 * cancels one that never ended, and an UP lifts every finger still down, one by one.
 */
internal class InjectedGesture {

    /** One event to inject. [action] is unmasked; [actionIndex] indexes [points]. */
    data class Event(val action: Int, val actionIndex: Int, val points: List<TouchPoint>)

    /** The fingers the phone has down, in the order they went down, with their last positions. */
    private val down = LinkedHashMap<Int, TouchPoint>()

    val active: Boolean get() = down.isNotEmpty()

    /** The events that carry [action] onto the phone; [points] hold every finger the car has down. */
    fun next(action: Int, actionIndex: Int, points: List<TouchPoint>): List<Event> {
        val out = mutableListOf<Event>()
        when (action) {
            CANCEL -> cancel()?.let(out::add)
            DOWN -> {
                cancel()?.let(out::add)
                sync(points, out)
            }
            MOVE, POINTER_DOWN -> {
                val pressed = sync(points, out)
                // A move, or a finger already down landing again, still moves the rest.
                if (action == MOVE && !pressed && down.isNotEmpty()) out += Event(MOVE, 0, down.values.toList())
            }
            POINTER_UP -> {
                val lifted = points.getOrNull(actionIndex)?.id
                sync(points, out)
                if (lifted != null) lift(lifted, out)
            }
            UP -> {
                sync(points, out)
                down.keys.toList().forEach { lift(it, out) }
            }
        }
        return out
    }

    /** A CANCEL for every finger down, or null with none; afterwards none are. */
    fun cancel(): Event? {
        if (down.isEmpty()) return null
        val event = Event(CANCEL, 0, down.values.toList())
        down.clear()
        return event
    }

    /**
     * Brings the phone's fingers in line with [points]: lifts those the car no longer reports,
     * presses those it reports for the first time, and updates where the rest are. True when it
     * pressed any.
     */
    private fun sync(points: List<TouchPoint>, out: MutableList<Event>): Boolean {
        val ids = points.mapTo(HashSet()) { it.id }
        down.keys.filter { it !in ids }.forEach { lift(it, out) }
        points.forEach { p -> if (p.id in down) down[p.id] = p }
        var pressed = false
        for (p in points) {
            if (p.id in down) continue
            down[p.id] = p
            val now = down.values.toList()
            out += Event(if (now.size == 1) DOWN else POINTER_DOWN, now.size - 1, now)
            pressed = true
        }
        return pressed
    }

    private fun lift(id: Int, out: MutableList<Event>) {
        if (id !in down) return
        val now = down.values.toList()
        val index = now.indexOfFirst { it.id == id }
        out += Event(if (now.size == 1) UP else POINTER_UP, index, now)
        down.remove(id)
    }

    companion object {
        const val DOWN = 0
        const val UP = 1
        const val MOVE = 2
        const val CANCEL = 3
        const val POINTER_DOWN = 5
        const val POINTER_UP = 6
    }
}
