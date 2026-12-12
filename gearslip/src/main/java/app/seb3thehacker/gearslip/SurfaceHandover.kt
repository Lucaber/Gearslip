package app.seb3thehacker.gearslip

import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.Looper
import android.view.Surface

/**
 * Hands the encoder's Surface from one virtual display to the next without losing the picture.
 *
 * A Surface takes one producer at a time, and releasing a virtual display only lets go of its
 * Surface a moment later, inside SurfaceFlinger. A display created on the same Surface in that
 * moment is refused ("connect: already connected"), and SurfaceFlinger never tries again: the
 * new display draws, but nothing reaches the encoder and the car's picture freezes. Seen going
 * from Gearslip's car screen to screen sharing, with 12 ms between the two.
 *
 * So once the old producer has surely gone, the new display is taken off the Surface and put
 * back, which has SurfaceFlinger connect it afresh. When the first connect had worked, the cost
 * is one dropped frame.
 */
internal object SurfaceHandover {

    /** Long enough for SurfaceFlinger to have let the old display go. */
    private const val SETTLE_MS = 250L

    /** A frame or more between off and on, so SurfaceFlinger sees two changes rather than none. */
    private const val GAP_MS = 50L

    private val main = Handler(Looper.getMainLooper())

    /** Reconnects [display] to [surface], unless either has moved on by then. */
    fun reconnectSoon(display: VirtualDisplay, surface: Surface) {
        main.postDelayed({
            if (display.surface !== surface || !surface.isValid) return@postDelayed
            runCatching { display.surface = null }
            main.postDelayed({
                if (display.surface == null && surface.isValid) runCatching { display.surface = surface }
            }, GAP_MS)
        }, SETTLE_MS)
    }
}
