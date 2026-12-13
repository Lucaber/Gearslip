package app.seb3thehacker.gearslip.car

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import app.seb3thehacker.gearslip.GearslipLog
import app.seb3thehacker.gearslip.mirror.PhoneMirror
import app.seb3thehacker.gearslip.shizuku.ShellBridge

/**
 * The knob while the phone's screen is shared: it moves around the phone's own screen, the way a
 * keyboard does. A turn is Tab, or Shift+Tab the other way, since Tab reaches every control and
 * a wheel only goes one way or the other (arrow keys skipped controls side by side). A press is
 * Enter, and a nudge an arrow key. All of it goes in through Shizuku, as the touches do.
 *
 * The nav bar stays reachable: once the knob has been used, Back hands it to Gearslip's own car
 * screen ([toCar]), where it moves along the nav bar as anywhere else, and Back from there leaves
 * screen sharing as before. Turning back onto the phone's picture hands the knob to the phone
 * again ([toPhone]). Left untouched, the knob changes nothing: Back leaves straight away. So does
 * it without a nav bar to hand over to ([navBar] false: the driver hid it while sharing).
 *
 * It lets go when a card with buttons of its own comes up over the car screen, as [MapKnob]
 * does, and without Shizuku's shell, so the knob always moves something.
 */
internal class MirrorKnob(private val navBar: Boolean, private val toCar: () -> Unit) : CarKeys.KnobTaker {

    private val log = GearslipLog.tagged("mirror-knob")
    private val main = Handler(Looper.getMainLooper())

    /** The knob moves around the phone, rather than Gearslip's car screen. */
    @Volatile private var onPhone = true

    /** The knob did something on the phone since it got there, so Back hands it over rather than leaving. */
    @Volatile private var used = false

    /** Pressed keys sent to the phone, so their lifts go there too even if the knob moved on meanwhile. */
    private val held = mutableSetOf<Int>()

    /** The knob landed on the phone's picture in the car screen. Main thread. */
    fun toPhone() {
        if (onPhone) return
        onPhone = true
        used = true
        log.i("the knob moves around the phone")
    }

    override fun take(event: CarKeys.KnobEvent): Boolean {
        // A lift for a key the phone got the press of goes to the phone, whatever else changed.
        if (event is CarKeys.KnobEvent.Key && !event.down && synchronized(held) { held.remove(event.keyCode) }) {
            send(phoneKey(event.keyCode), KeyEvent.ACTION_UP)
            return true
        }
        if (!onPhone || carOverlayUp() || !ShellBridge.connected || !PhoneMirror.active.value) return false
        when (event) {
            is CarKeys.KnobEvent.Turn -> {
                val shift = if (event.steps < 0) SHIFT else 0
                repeat(kotlin.math.abs(event.steps).coerceAtMost(MAX_STEPS)) {
                    send(KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN, shift)
                    send(KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_UP, shift)
                }
            }
            is CarKeys.KnobEvent.Key -> {
                if (!event.down) return false
                synchronized(held) { held += event.keyCode }
                send(phoneKey(event.keyCode), KeyEvent.ACTION_DOWN)
            }
            CarKeys.KnobEvent.Back -> {
                if (!used || !navBar) return false
                onPhone = false
                log.i("Back: the knob moves to the nav bar")
                main.post(toCar)
                return true
            }
        }
        used = true
        return true
    }

    /** The press is Enter, which every app takes as "do it" with the keyboard; nudges stay arrows. */
    private fun phoneKey(carKey: Int): Int = when (carKey) {
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> KeyEvent.KEYCODE_ENTER
        else -> carKey
    }

    private fun send(keyCode: Int, action: Int, meta: Int = 0) {
        val now = SystemClock.uptimeMillis()
        val event = KeyEvent(
            now, now, action, keyCode, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD,
        )
        ShellBridge.now { it.injectKey(event, Display.DEFAULT_DISPLAY) }
    }

    private companion object {
        const val SHIFT = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        const val MAX_STEPS = 5
    }
}
