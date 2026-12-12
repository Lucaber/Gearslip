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
 * Screen-sharing touches through Shizuku: every finger the car reports, as one real touch on the
 * phone's own screen, so pinching, rotating and two-finger scrolling work as they do by hand.
 *
 * The accessibility relay ([TouchRelayService]) can only replay one finger, as a path traced in
 * short pieces. The shell may inject input events outright, the way `adb shell input` does, so
 * here the car's own touch is handed on whole, with only its coordinates moved from the car
 * frame onto the phone.
 *
 * Which way a gesture goes is settled when its first finger lands: through the shell when it's
 * connected, otherwise through the relay, and never a mix of the two within one gesture.
 */
internal class MirrorShellTouch {

    private val log = GearslipLog.tagged("mirror-touch")

    private var holding = false

    /** The gesture in progress goes through the shell. */
    private var viaShell = false

    /** The gesture in progress began on the letterbox bars, which leave the mirror on lift. */
    private var onBars = false

    private var downTime = 0L

    /** Mirroring began: brings the shell up ahead of the first touch, when Shizuku can. */
    fun start(context: Context) {
        if (holding || ShizukuSetup.state.value != ShizukuSetup.State.READY) return
        holding = true
        ShellBridge.acquire(context)
    }

    /** Mirroring ended. */
    fun stop() {
        if (!holding) return
        holding = false
        viaShell = false
        onBars = false
        ShellBridge.release()
    }

    /**
     * Takes a car touch while mirroring. Returns false when this gesture isn't going through the
     * shell, for the caller to hand it to the one-finger relay instead.
     */
    fun handle(context: Context, action: Int, actionIndex: Int, points: List<TouchPoint>): Boolean {
        if (points.isEmpty()) return viaShell
        if (action == MotionEvent.ACTION_DOWN) {
            viaShell = holding && ShellBridge.connected
            if (!viaShell) {
                log.i("one finger through the relay: shell ${if (holding) "held but not connected yet" else "not held"}, Shizuku ${ShizukuSetup.state.value.name.lowercase()}")
                // Shizuku came up after mirroring began: hold the shell now, for the next gesture.
                start(context)
                return false
            }
            val first = points[0]
            onBars = PhoneMirror.mapToPhone(context, first.x, first.y) == null
            downTime = SystemClock.uptimeMillis()
            log.i("${points.size} finger(s) down through the shell${if (onBars) ", on the bars" else ""}")
        }
        if (!viaShell) return false

        if (onBars) {
            // Nothing on the phone hears a gesture that began on the bars; lifting it leaves.
            if (action == MotionEvent.ACTION_UP) PhoneMirror.requestStop()
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) onBars = false
            return true
        }

        val phone = PhoneMirror.phoneSize(context) ?: return true
        val (frameW, frameH) = PhoneMirror.frameSize
        // A later finger straying onto the bars is held at the screen's edge rather than dropped,
        // so the phone sees the same fingers the car does.
        val mapped = points.map {
            PhoneMirror.letterbox(frameW, frameH, phone.x.toFloat(), phone.y.toFloat(), it.x, it.y, clamp = true)
                ?: return true
        }
        val properties = Array(points.size) { i ->
            MotionEvent.PointerProperties().apply {
                id = points[i].id
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(points.size) { i ->
            MotionEvent.PointerCoords().apply {
                x = mapped[i].first
                y = mapped[i].second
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
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) viaShell = false
        return true
    }
}
