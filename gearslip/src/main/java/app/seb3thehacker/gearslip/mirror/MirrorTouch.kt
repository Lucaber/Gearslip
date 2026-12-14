package app.seb3thehacker.gearslip.mirror

import android.content.Context
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.MotionEvent
import app.seb3thehacker.gearslip.GearslipLog
import app.seb3thehacker.gearslip.TouchPoint
import app.seb3thehacker.gearslip.shizuku.ShellBridge
import app.seb3thehacker.gearslip.shizuku.ShizukuSetup

/**
 * Touches on the mirror, carried onto the phone's own screen. Coordinates come in as the mirror's
 * Surface has them and are moved onto the phone with [PhoneMirror.letterbox].
 *
 * Through Shizuku, every finger the car reports goes over as one real touch, so pinching,
 * rotating and two-finger scrolling work as they do by hand: the shell may inject input events
 * outright, the way `adb shell input` does. Without it, the accessibility relay
 * ([TouchRelayService]) replays the first finger, as a path traced in short pieces.
 *
 * Which way a gesture goes is settled when its first finger lands, and never mixed within one.
 * A gesture that starts on the padding beside the phone's picture reaches nothing.
 *
 * Four fingers anywhere on the mirror leave screen sharing ([onFourFingers]): the phone never
 * sees the gesture as one. Through the shell the fingers it already has are cancelled, so the app
 * under them does nothing; the relay can't cancel, only lift, so its finger may count as a tap.
 */
internal class MirrorTouch(private val onFourFingers: () -> Unit) {

    private val log = GearslipLog.tagged("mirror-touch")

    private var holding = false

    /** The gesture in progress goes through the shell. */
    private var viaShell = false

    /** The gesture in progress began on the padding beside the phone's picture. */
    private var onPadding = false

    private var downTime = 0L

    /** Four fingers came down in the gesture in progress: the rest of it goes nowhere. */
    private var leaving = false

    /** The fingers the phone has down, kept to a gesture Android accepts. */
    private val gesture = InjectedGesture()

    /** Fingers an earlier drive may have left down on the phone were cancelled. */
    private var unstuck = false

    /** Mirroring began: brings the shell up ahead of the first touch, when Shizuku can. */
    fun start(context: Context) {
        if (holding || ShizukuSetup.state.value != ShizukuSetup.State.READY) return
        holding = true
        ShellBridge.acquire(context)
    }

    /** Mirroring ended: lifts whatever the phone still has down, so nothing stays pressed. */
    fun stop() {
        if (!holding) return
        gesture.cancel()?.let(::post)
        holding = false
        viaShell = false
        onPadding = false
        ShellBridge.release()
    }

    /** A touch on the mirror. [action] is already masked; [points] hold every finger down. */
    fun handle(context: Context, action: Int, actionIndex: Int, points: List<TouchPoint>) {
        if (points.isEmpty()) return
        if (action == MotionEvent.ACTION_DOWN) {
            leaving = false
            val first = points[0]
            onPadding = PhoneMirror.mapToPhone(context, first.x, first.y) == null
            viaShell = holding && ShellBridge.connected
            downTime = SystemClock.uptimeMillis()
            if (onPadding) {
                log.i("finger down beside the phone's picture - ignored")
            } else if (viaShell) {
                log.i("${points.size} finger(s) down through the shell")
                if (!unstuck) {
                    unstuck = true
                    cancelLeftovers()
                }
            } else {
                log.i("one finger through the relay: shell ${if (holding) "held but not connected yet" else "not held"}, Shizuku ${ShizukuSetup.state.value.name.lowercase()}")
                // Shizuku came up after mirroring began: hold the shell now, for the next gesture.
                start(context)
            }
        }
        if (leaving) return
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            // Logged, so a car whose screen reports fewer fingers than four shows up in the log.
            log.i("${points.size} fingers down")
            if (points.size >= EXIT_FINGERS) {
                leaving = true
                log.i("$EXIT_FINGERS fingers on the picture - leaving screen sharing")
                if (!onPadding) {
                    if (viaShell) {
                        // Exactly the fingers the phone has: the one landing now never reached it.
                        gesture.cancel()?.let(::post)
                    } else {
                        relay(context, MotionEvent.ACTION_CANCEL, points[0])
                    }
                }
                onFourFingers()
                return
            }
        }
        if (onPadding) return
        if (viaShell) inject(context, action, actionIndex, points) else relay(context, action, points[0])
    }

    private fun inject(context: Context, action: Int, actionIndex: Int, points: List<TouchPoint>) {
        val phone = PhoneMirror.phoneSize(context)
        val (frameW, frameH) = PhoneMirror.frameSize
        // A later finger straying onto the padding is held at the screen's edge rather than
        // dropped, so the phone sees the same fingers the car does. Unmappable, the touch still
        // goes, so the phone's idea of which fingers are down never drifts from ours.
        val mapped = points.map {
            val at = phone?.let { size ->
                PhoneMirror.letterbox(frameW, frameH, size.x.toFloat(), size.y.toFloat(), it.x, it.y, clamp = true)
            }
            TouchPoint(it.id, at?.first ?: 0f, at?.second ?: 0f)
        }
        gesture.next(action, actionIndex, mapped).forEach(::post)
    }

    /**
     * Android refuses every injected touch while it believes an earlier one is still down, and
     * keeps believing it until the phone restarts (see [InjectedGesture]). Gearslip can't ask which
     * fingers those are, so this cancels the likely sets, the ids cars count from: Android takes
     * the one that matches and refuses the rest, which changes nothing.
     */
    private fun cancelLeftovers() {
        for (count in 1..MAX_LEFTOVER_FINGERS) {
            post(InjectedGesture.Event(MotionEvent.ACTION_CANCEL, 0, List(count) { TouchPoint(it, 0f, 0f) }))
        }
    }

    /** One event onto the phone's screen; its points are already on the phone's coordinates. */
    private fun post(event: InjectedGesture.Event) {
        val points = event.points
        val action = event.action
        val actionIndex = event.actionIndex
        val properties = Array(points.size) { i ->
            MotionEvent.PointerProperties().apply {
                id = points[i].id
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(points.size) { i ->
            MotionEvent.PointerCoords().apply {
                x = points[i].x
                y = points[i].y
                pressure = 1f
                size = 1f
            }
        }
        val encoded = when (action) {
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP ->
                action or (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            else -> action
        }
        val event = MotionEvent.obtain(
            downTime, SystemClock.uptimeMillis(), encoded, points.size, properties, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        // The call is one-way, so the event is copied out before it returns and ours can go.
        ShellBridge.now { it.injectMotion(event, Display.DEFAULT_DISPLAY) }
        event.recycle()
    }

    /** The first finger only: the relay replays one touch at a time. */
    private fun relay(context: Context, action: Int, finger: TouchPoint) {
        val relay = TouchRelayService.instance ?: return
        // Clamped like the shell's: a drag that leaves the picture ends on its edge.
        val (frameW, frameH) = PhoneMirror.frameSize
        val phone = PhoneMirror.phoneSize(context) ?: return
        val (x, y) = PhoneMirror.letterbox(frameW, frameH, phone.x.toFloat(), phone.y.toFloat(), finger.x, finger.y, clamp = true)
            ?: return
        when (action) {
            MotionEvent.ACTION_DOWN -> relay.down(x, y)
            MotionEvent.ACTION_MOVE -> relay.move(x, y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> relay.up(x, y)
        }
    }

    private companion object {
        /** Fingers on the picture at once that leave screen sharing. */
        const val EXIT_FINGERS = 4

        /** The most fingers [cancelLeftovers] looks for. */
        const val MAX_LEFTOVER_FINGERS = 5
    }
}
