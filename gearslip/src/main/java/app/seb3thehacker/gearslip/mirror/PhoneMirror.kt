package app.seb3thehacker.gearslip.mirror

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Point
import android.graphics.PointF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Surface
import app.seb3thehacker.gearslip.GearslipLog
import app.seb3thehacker.gearslip.shizuku.ShellBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku

/**
 * Mirrors the phone's screen onto the car, inside Gearslip's own car screen.
 *
 * The platform will not let a normal app render another app onto a display it owns (an
 * activity may only be placed on a virtual display whose owner shares its uid, and doing it
 * for someone else's app needs INTERNAL_SYSTEM_WINDOW - see ScreenProjector.launchApp).
 * Mirroring sidesteps that: the app runs where it always does, on the phone's own display,
 * and a copy of that display is drawn into a Surface the car screen hands over: the
 * SurfaceView of [app.seb3thehacker.gearslip.car.PhoneMirrorScreen], laid out like any other
 * car screen. The car screen stays up the whole time, so the copy is fitted into the part of
 * the frame the car really shows, and the nav bar, the music and the map all carry on. (Drawn
 * straight into the car's video instead, it filled the whole frame, and a car that crops the
 * frame's edges cut the top and bottom off a portrait phone.) Touch makes the return trip
 * through [MirrorTouch].
 *
 * There are two ways to make the copy. With Shizuku running as root, the shell service makes it
 * as a secure display ([beginAsRoot]): apps that block screenshots with FLAG_SECURE show instead
 * of a black screen, and no consent is asked. Otherwise it's MediaProjection ([begin]), whose
 * token [MirrorService] produces after the phone's consent dialog, because Android only hands
 * one over while a foreground service of type mediaProjection is running.
 */
object PhoneMirror {

    enum class State {
        /** No mirror, and none on the way. */
        OFF,
        /** The car screen wants one: waiting on the phone's consent, or on the shell. */
        ASKING,
        /** The phone is on the car screen. */
        LIVE,
    }

    private val _state = MutableStateFlow(State.OFF)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _active = MutableStateFlow(false)

    /** True while the phone is on the car screen. */
    val active: StateFlow<Boolean> = _active.asStateFlow()

    private fun setState(value: State) {
        _state.value = value
        _active.value = value == State.LIVE
    }

    private val _token = MutableStateFlow<MediaProjection?>(null)

    /** Consent granted and redeemed, waiting for the car screen's Surface to draw into. */
    val token: StateFlow<MediaProjection?> = _token.asStateFlow()

    private var display: VirtualDisplay? = null
    private var media: MediaProjection? = null
    private var frameWidth = 0
    private var frameHeight = 0

    /** Wired up by the activity, the only thing that can put up the consent dialog. Main thread. */
    internal var onStartRequested: (() -> Unit)? = null

    /** Asks the phone to put up the screen-capture consent dialog. Safe to call from the car. */
    fun requestStart() {
        if (_state.value == State.LIVE) return
        setState(State.ASKING)
        val ask = onStartRequested
        if (ask == null) {
            GearslipLog.w("mirror: nothing on the phone can ask for screen capture")
            setState(State.OFF)
        } else {
            ask()
        }
    }

    /** The driver said no on the phone. */
    internal fun declined() {
        if (_state.value == State.ASKING) setState(State.OFF)
    }

    /** [MirrorService] redeemed the consent; the car screen picks the token up. */
    internal fun tokenArrived(token: MediaProjection) {
        if (_state.value != State.ASKING) {
            // Nobody waits for it any more: the car screen went away while the dialog was up.
            runCatching { token.stop() }
            return
        }
        token.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                GearslipLog.w("media projection stopped (revoked or replaced)")
                main.post { if (media === token || _token.value === token) end() }
            }
        }, null)
        _token.value = token
    }

    /** Ends the mirror, whoever asked: the car screen leaving, the driving lock, the session. */
    fun requestStop() = end()

    private val main = Handler(Looper.getMainLooper())

    /** The shell's mirror display, or -1. */
    private var shellDisplay = -1

    /** Holding [ShellBridge] for a root mirror, live or still being made. */
    private var viaShell = false

    /** Bumped whenever a mirror is let go of, so a root mirror arriving after that is thrown away. */
    private var generation = 0

    /** Root mirroring failed once; MediaProjection only, until Gearslip restarts. */
    private var rootFailed = false

    /** Shizuku is up, allowed, and running as root, so [beginAsRoot] can work. */
    fun canMirrorAsRoot(): Boolean = !rootFailed && runCatching {
        Shizuku.pingBinder() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED &&
            Shizuku.getUid() == 0
    }.getOrDefault(false)

    /**
     * Draws the phone's screen into [surface] through the root shell, as a secure display.
     * [done] runs on the main thread with whether it worked; on false the caller should fall
     * back to MediaProjection. It doesn't run at all when the mirror was ended first.
     */
    fun beginAsRoot(context: Context, surface: Surface, width: Int, height: Int, densityDpi: Int, done: (Boolean) -> Unit) {
        releaseDisplays()
        val attempt = generation
        frameWidth = width
        frameHeight = height
        viaShell = true
        setState(State.ASKING)
        ShellBridge.acquire(context)

        fun fail(why: String) {
            GearslipLog.w("root mirror unavailable ($why) - using screen capture instead")
            rootFailed = true
            // Not [end]: the car screen is still there, and asks for consent next.
            releaseDisplays()
            done(false)
        }

        // The shell starts in a moment, but if Shizuku died on the way it never does.
        val timeout = Runnable { if (attempt == generation && shellDisplay < 0) fail("the shell didn't answer") }
        main.postDelayed(timeout, ROOT_TIMEOUT_MS)

        ShellBridge.call { shell ->
            val id = runCatching { shell.createMirror(surface, width, height, densityDpi) }.getOrDefault(-1)
            main.post {
                if (attempt != generation) {
                    // Ended, or given up on, while the shell was busy: don't leave it drawing.
                    if (id >= 0) ShellBridge.call { runCatching { it.releaseDisplay(id) } }
                    return@post
                }
                main.removeCallbacks(timeout)
                if (id < 0) return@post fail("the shell couldn't make a secure display")
                shellDisplay = id
                setState(State.LIVE)
                GearslipLog.i("mirroring the phone into ${width}x$height as root, secure windows included")
                done(true)
            }
        }
    }

    /**
     * Draws the phone's screen into [surface] with the consent [token]. Returns whether the
     * mirror is live.
     */
    fun begin(token: MediaProjection, surface: Surface, width: Int, height: Int, densityDpi: Int): Boolean {
        releaseDisplays()
        _token.value = null
        media = token
        frameWidth = width
        frameHeight = height
        display = try {
            token.createVirtualDisplay(
                "gearslip-mirror", width, height, densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null,
            )
        } catch (t: Throwable) {
            GearslipLog.e("mirror display failed", t)
            null
        }
        if (display == null) {
            end()
            return false
        }
        setState(State.LIVE)
        GearslipLog.i("mirroring the phone into ${width}x$height")
        return true
    }

    private var pendingLaunch: String? = null

    /**
     * Remembers [packageName] to start once the mirror is live, or starts it now if it already
     * is. Not launched straight away, because consent has to be granted while Gearslip is still
     * the foreground app - starting the other app first would push us into the background,
     * where no dialog can be shown.
     */
    fun open(context: Context, packageName: String) {
        if (_state.value == State.LIVE) {
            PhoneApps.launch(context, packageName)
        } else {
            pendingLaunch = packageName
        }
    }

    /** Called by the car screen once the mirror is live. */
    fun launchPending(context: Context) {
        val packageName = pendingLaunch ?: return
        pendingLaunch = null
        PhoneApps.launch(context, packageName)
    }

    /** Lets go of the mirror and everything it holds. */
    fun end() {
        // Before anything else, so the phone gets its own size back on every way out.
        PhoneScreenFit.restore()
        MirrorWakeLock.release()
        releaseDisplays()
        val unused = _token.value
        _token.value = null
        runCatching { unused?.stop() }
        val token = media
        media = null
        runCatching { token?.stop() }
        if (unused != null || token != null) MirrorService.stop()
        pendingLaunch = null
        setState(State.OFF)
    }

    /** Stops drawing, keeping any consent and the state as they are. */
    private fun releaseDisplays() {
        generation++
        runCatching { display?.release() }
        display = null
        val id = shellDisplay
        shellDisplay = -1
        // Synchronous, so the Surface is free before whatever comes next draws into it.
        if (id >= 0) ShellBridge.now { runCatching { it.releaseDisplay(id) } }
        if (viaShell) {
            viaShell = false
            ShellBridge.release()
        }
    }

    private const val ROOT_TIMEOUT_MS = 5_000L

    /**
     * Maps a touch on the mirror, in the coordinates of the Surface it's drawn into, onto the
     * phone's screen.
     *
     * Mirroring letterboxes: the phone's display is scaled to fit the Surface with its aspect
     * kept, so the live content occupies a centred sub-rectangle and everything outside it is
     * padding that no window can receive. The size is read per call rather than cached because
     * rotating the phone changes the shape of the mirror underneath us.
     *
     * Returns null for a touch that landed on the padding.
     */
    fun mapToPhone(context: Context, x: Float, y: Float): PointF? {
        val size = phoneSize(context) ?: return null
        val (px, py) = letterbox(frameWidth, frameHeight, size.x.toFloat(), size.y.toFloat(), x, y) ?: return null
        return PointF(px, py)
    }

    /**
     * The phone's screen as the mirror copies it: its size in the rotation it has right now.
     *
     * Read through the application, never through Gearslip's activity. While mirroring, the
     * activity sits in the background and stops getting configuration changes, and both its
     * window size and a Display reached through it (Display turns its sizes to its context's
     * rotation) stayed portrait after the phone turned to landscape. Taps then landed beside a
     * narrow portrait column, or inside it and went off the bottom of the real screen. The
     * application's configuration follows the phone as it turns.
     */
    fun phoneSize(context: Context): Point? {
        val display = context.applicationContext.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val size = Point()
        @Suppress("DEPRECATION") // the size in the current rotation, which is what the mirror copies
        display.getRealSize(size)
        return size.takeIf { it.x > 0 && it.y > 0 }
    }

    /**
     * [x], [y] in a [frameWidth] x [frameHeight] frame that shows a [phoneWidth] x [phoneHeight]
     * screen fitted inside it and centred, as a point on that screen; null on the padding, or with
     * [clamp] the nearest point on the screen's edge instead.
     */
    internal fun letterbox(
        frameWidth: Int,
        frameHeight: Int,
        phoneWidth: Float,
        phoneHeight: Float,
        x: Float,
        y: Float,
        clamp: Boolean = false,
    ): Pair<Float, Float>? {
        if (frameWidth <= 0 || frameHeight <= 0 || phoneWidth <= 0f || phoneHeight <= 0f) return null
        val scale = minOf(frameWidth / phoneWidth, frameHeight / phoneHeight)
        val offsetX = (frameWidth - phoneWidth * scale) / 2f
        val offsetY = (frameHeight - phoneHeight * scale) / 2f

        val px = (x - offsetX) / scale
        val py = (y - offsetY) / scale
        if (clamp) return px.coerceIn(0f, phoneWidth - 1f) to py.coerceIn(0f, phoneHeight - 1f)
        if (px < 0f || py < 0f || px > phoneWidth || py > phoneHeight) return null
        return px to py
    }

    /** The size of the Surface the running mirror draws into, for [letterbox] from elsewhere. */
    internal val frameSize: Pair<Int, Int> get() = frameWidth to frameHeight
}
