package app.seb3thehacker.gearslip.car

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import app.seb3thehacker.gearslip.GearslipLog
import app.seb3thehacker.gearslip.shizuku.ShellBridge

/**
 * The knob on a phone app's picture: the phone's own screen while it's shared, or a phone app
 * Shizuku runs on a display of its own. It moves around the app the way a keyboard does. A turn
 * is Tab, or Shift+Tab the other way, since Tab reaches every control and a wheel only goes one
 * way or the other (arrow keys skipped controls side by side). A press is Enter, and a nudge an
 * arrow key. All of it goes in through Shizuku, as the touches do, to the display [display]
 * names: -1 while there's nothing to send to yet.
 *
 * With [backToCar], the nav bar stays reachable: once the knob has been used, Back hands it to
 * Gearslip's own car screen ([toCar]), where it moves along the nav bar as anywhere else, and
 * Back from there does what it always does. Turning back onto the picture hands the knob to the
 * app again ([toPhone]). Left untouched, the knob changes nothing: Back acts straight away.
 * Without it, Back is never the knob's, so it reaches the app or the car screen as before.
 *
 * It lets go when a card with buttons of its own comes up over the car screen, as [MapKnob]
 * does, and without Shizuku's shell, so the knob always moves something.
 */
internal class PhoneKnob(
    private val display: () -> Int,
    private val backToCar: Boolean,
    private val toCar: () -> Unit = {},
) : CarKeys.KnobTaker {

    private val log = GearslipLog.tagged("phone-knob")
    private val main = Handler(Looper.getMainLooper())

    /** The knob moves around the phone, rather than Gearslip's car screen. */
    @Volatile private var onPhone = true

    /** The knob did something on the phone since it got there, so Back hands it over rather than leaving. */
    @Volatile private var used = false

    /** Pressed keys sent to the app, and the display each went to, so their lifts follow even if the knob moved on. */
    private val held = mutableMapOf<Int, Int>()

    /** The knob landed on the app's picture in the car screen. Main thread. */
    fun toPhone() {
        if (onPhone) return
        onPhone = true
        used = true
        log.i("the knob moves around the phone app")
    }

    override fun take(event: CarKeys.KnobEvent): Boolean {
        // A lift for a key the app got the press of goes to the app, whatever else changed.
        if (event is CarKeys.KnobEvent.Key && !event.down) {
            val pressedOn = synchronized(held) { held.remove(event.keyCode) }
            if (pressedOn != null) {
                send(phoneKey(event.keyCode), KeyEvent.ACTION_UP, pressedOn)
                return true
            }
        }
        val target = display()
        if (!onPhone || target < 0 || carOverlayUp() || !ShellBridge.connected) return false
        when (event) {
            is CarKeys.KnobEvent.Turn -> {
                val shift = if (event.steps < 0) SHIFT else 0
                repeat(kotlin.math.abs(event.steps).coerceAtMost(MAX_STEPS)) {
                    send(KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN, target, shift)
                    send(KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_UP, target, shift)
                }
            }
            is CarKeys.KnobEvent.Key -> {
                if (!event.down) return false
                synchronized(held) { held[event.keyCode] = target }
                send(phoneKey(event.keyCode), KeyEvent.ACTION_DOWN, target)
            }
            CarKeys.KnobEvent.Back -> {
                if (!used || !backToCar) return false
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

    private fun send(keyCode: Int, action: Int, displayId: Int, meta: Int = 0) {
        val now = SystemClock.uptimeMillis()
        val event = KeyEvent(
            now, now, action, keyCode, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD,
        )
        ShellBridge.now { it.injectKey(event, displayId) }
    }

    private companion object {
        const val SHIFT = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        const val MAX_STEPS = 5
    }
}
