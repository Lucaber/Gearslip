package app.seb3thehacker.gearslip.mirror

import android.content.Context
import android.os.Handler
import android.os.Looper
import app.seb3thehacker.gearslip.GearslipLog
import app.seb3thehacker.gearslip.shizuku.IShellService
import app.seb3thehacker.gearslip.shizuku.ShellBridge
import app.seb3thehacker.gearslip.shizuku.ShizukuSetup
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * While the phone is shared, fits the phone's screen to the car's mirror panel, so the copy fills
 * the panel instead of sitting between black bars:
 * - `wm size` gives the screen the panel's shape. The phone itself shows the bars meanwhile.
 * - The phone is locked turned the panel's way (landscape, on a car). An app that only does
 *   portrait still turns it while it's on top; the lock turns it back once it's gone.
 * - The phone's screen is turned down as far as it goes, with auto-brightness off: nobody looks
 *   at it, and the copy on the car keeps its own brightness, since only the backlight changes.
 *
 * Needs Shizuku: the shell may do all of it, no root needed.
 *
 * A phone left at the wrong size, stuck sideways or dark, is the one thing that must not happen, so
 * what to put back is saved before anything changes, and put back when sharing ends however it
 * ends ([PhoneMirror.end]). If Gearslip dies first, or Shizuku does, it's put back the next time
 * Shizuku is up and nothing is shared ([recover], from [ShizukuSetup.refresh]).
 *
 * Touch needs nothing special: the phone's size as Gearslip reads it ([PhoneMirror.phoneSize])
 * and the coordinates touches are injected in both follow the new size and turn.
 */
internal object PhoneScreenFit {

    private val log = GearslipLog.tagged("screen-fit")

    private const val PREFS = "gearslip_screen_fit"

    /** What `wm size` gets to put the phone back: `reset`, or the driver's own override. */
    private const val KEY_RESTORE = "restore"

    /** The turn to put back, as `<user rotation>:<free|lock>`: auto-rotate on or off. */
    private const val KEY_ROTATION = "rotation"

    /** The brightness to put back, as `<screen_brightness>:<screen_brightness_mode>`. */
    private const val KEY_BRIGHTNESS = "brightness"

    private val main = Handler(Looper.getMainLooper())

    private var appContext: Context? = null

    /** This process changed the phone, or is about to, and holds the shell for putting it back. Main thread. */
    private var applied = false

    /** Leftovers are being put back. Main thread. */
    private var recovering = false

    /** Bumped on [restore], so a fit still waiting for the shell is dropped. */
    @Volatile private var generation = 0

    /** Sharing went live into a [panelWidth] x [panelHeight] panel. Main thread. */
    fun fit(context: Context, panelWidth: Int, panelHeight: Int) {
        if (applied || panelWidth <= 0 || panelHeight <= 0) return
        if (ShizukuSetup.state.value != ShizukuSetup.State.READY) {
            log.i("Shizuku isn't ready, so the phone keeps its shape, turn and brightness, and the picture its bars")
            return
        }
        val app = context.applicationContext
        appContext = app
        applied = true
        val attempt = ++generation
        // Xiaomi phones turn the backlight right off at 0, as Fermata found; elsewhere 0 is the dimmest it lights.
        val dimmest = if (android.os.Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)) 1 else 0
        ShellBridge.acquire(app)
        ShellBridge.call { shell ->
            if (attempt != generation) return@call
            val sizes = WmSize.parse(shell.output("wm size"))
            if (sizes == null) log.w("couldn't read the phone's size from wm size") else size(app, shell, sizes, panelWidth, panelHeight)
            turn(app, shell, sizes?.physical, panelWidth, panelHeight)
            dim(app, shell, dimmest)
        }
    }

    /** Turns the phone's screen down to [level], with auto-brightness off so it stays there. Shell thread. */
    private fun dim(app: Context, shell: IShellService, level: Int) {
        val prefs = prefs(app)
        // Saved before the change, and only once, as the size is.
        if (!prefs.contains(KEY_BRIGHTNESS)) {
            val brightness = shell.output("settings get system screen_brightness").trim().toIntOrNull()
            val mode = shell.output("settings get system screen_brightness_mode").trim().toIntOrNull() ?: 0
            if (brightness == null) {
                log.w("couldn't read the phone's brightness, so it isn't turned down")
                return
            }
            prefs.edit().putString(KEY_BRIGHTNESS, "$brightness:$mode").commit()
        }
        val manual = shell.run("settings put system screen_brightness_mode 0")
        val down = shell.run("settings put system screen_brightness $level")
        log.i("phone's screen turned down to $level: exit $manual, $down")
    }

    /** Shell thread. */
    private fun size(app: Context, shell: IShellService, sizes: WmSize.Sizes, panelWidth: Int, panelHeight: Int) {
        val target = WmSize.fitted(sizes.current, panelWidth, panelHeight)
        if (target == sizes.current) {
            log.i("the phone already has the panel's shape (${target.first}x${target.second})")
            return
        }
        val prefs = prefs(app)
        // Saved before the change, and only once, so a leftover from a crash isn't taken
        // for the driver's own size.
        if (!prefs.contains(KEY_RESTORE)) {
            prefs.edit().putString(KEY_RESTORE, sizes.override?.let { "${it.first}x${it.second}" } ?: "reset").commit()
        }
        val code = shell.run("wm size ${target.first}x${target.second}")
        log.i("phone sized to ${target.first}x${target.second} for a ${panelWidth}x$panelHeight panel (was ${sizes.current.first}x${sizes.current.second}): exit $code")
    }

    /** Locks the phone turned the panel's way. [natural] is its size unturned, when known. Shell thread. */
    private fun turn(app: Context, shell: IShellService, natural: Pair<Int, Int>?, panelWidth: Int, panelHeight: Int) {
        val prefs = prefs(app)
        // Saved before the change, and only once, as the size is.
        if (!prefs.contains(KEY_ROTATION)) {
            val auto = shell.output("settings get system accelerometer_rotation").trim() == "1"
            val user = shell.output("settings get system user_rotation").trim().toIntOrNull()?.takeIf { it in 0..3 } ?: 0
            prefs.edit().putString(KEY_ROTATION, "$user:${if (auto) "free" else "lock"}").commit()
        }
        val rotation = WmSize.rotationFor(natural, panelWidth, panelHeight)
        val lock = shell.run("cmd window user-rotation lock $rotation")
        log.i("phone locked at rotation $rotation: exit $lock")
    }

    /** Sharing ended: the phone gets its own size, turn and brightness back. Main thread. */
    fun restore() {
        generation++
        if (!applied) return
        applied = false
        val app = appContext ?: return
        // On the shell's thread, after any fit still running, so what it saved is there to read.
        ShellBridge.call { shell ->
            putBack(app, shell)
            ShellBridge.release()
        }
    }

    /**
     * Shizuku is up: if a size or turn was left behind by a Gearslip or a Shizuku that died while
     * sharing, puts it back. Main thread.
     */
    fun recover(context: Context) {
        if (applied || recovering || PhoneMirror.active.value) return
        val app = context.applicationContext
        val prefs = prefs(app)
        if (listOf(KEY_RESTORE, KEY_ROTATION, KEY_BRIGHTNESS).none(prefs::contains)) return
        log.w("the phone was left fitted to the car; putting its own size, turn and brightness back")
        recovering = true
        ShellBridge.acquire(app)
        ShellBridge.call { shell ->
            putBack(app, shell)
            ShellBridge.release()
            main.post { recovering = false }
        }
    }

    /** Puts back whatever was saved, each part forgotten once it's back. Shell thread. */
    private fun putBack(app: Context, shell: IShellService) {
        val prefs = prefs(app)
        fun run(command: String): Boolean {
            val code = runCatching { shell.run(command) }.getOrDefault(-1)
            log.i("$command: exit $code")
            return code == 0
        }
        prefs.getString(KEY_RESTORE, null)?.let { size ->
            if (run("wm size $size")) prefs.edit().remove(KEY_RESTORE).commit()
        }
        prefs.getString(KEY_ROTATION, null)?.let { saved ->
            val user = saved.substringBefore(':').toIntOrNull() ?: 0
            // Locking first puts the driver's own turn back; freeing then hands it to the sensor again.
            var ok = run("cmd window user-rotation lock $user")
            if (saved.endsWith(":free")) ok = run("cmd window user-rotation free") && ok
            if (ok) prefs.edit().remove(KEY_ROTATION).commit()
        }
        prefs.getString(KEY_BRIGHTNESS, null)?.let { saved ->
            val brightness = saved.substringBefore(':').toIntOrNull()
            val mode = saved.substringAfter(':').toIntOrNull() ?: 0
            // The level first: with auto-brightness back on, it's the starting point it adjusts from.
            var ok = brightness == null || run("settings put system screen_brightness $brightness")
            ok = run("settings put system screen_brightness_mode $mode") && ok
            if (ok) prefs.edit().remove(KEY_BRIGHTNESS).commit()
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/** Reading `wm size` and working out the size and turn that fit the car. Sizes are width to height. */
internal object WmSize {

    /** `wm size`'s answer. [physical] and [override] are in the screen's natural orientation. */
    data class Sizes(val physical: Pair<Int, Int>, val override: Pair<Int, Int>?) {
        /** What the phone is set to now, and what the fit is worked out from. */
        val current: Pair<Int, Int> get() = override ?: physical
    }

    private val line = Regex("""(Physical|Override) size:\s*(\d+)x(\d+)""")

    fun parse(text: String): Sizes? {
        var physical: Pair<Int, Int>? = null
        var override: Pair<Int, Int>? = null
        for (match in line.findAll(text)) {
            val size = match.groupValues[2].toInt() to match.groupValues[3].toInt()
            if (match.groupValues[1] == "Physical") physical = size else override = size
        }
        return physical?.let { Sizes(it, override) }
    }

    /**
     * A size for a screen of [natural] size (natural orientation) with the shape of a
     * [panelWidth] x [panelHeight] panel, turned to match: one side of the screen stays, the
     * other gets shorter. Even, as display sizes like to be.
     */
    fun fitted(natural: Pair<Int, Int>, panelWidth: Int, panelHeight: Int): Pair<Int, Int> {
        val (w, h) = natural
        val short = min(w, h)
        val long = max(w, h)
        val panel = max(panelWidth, panelHeight).toDouble() / min(panelWidth, panelHeight)
        val phone = long.toDouble() / short
        val (s, l) = if (panel > phone) {
            // A wider panel than the phone: the long side stays, the short one shrinks.
            even(long / panel) to long
        } else {
            // A narrower one: the short side stays, the long one shrinks.
            short to even(short * panel)
        }
        return if (w <= h) s to l else l to s
    }

    /**
     * The rotation (0 to 3, as `cmd window user-rotation lock` takes it) that turns a screen of
     * [natural] size the way a [panelWidth] x [panelHeight] panel is. Phones are upright by
     * nature, so an unknown screen is taken for one, and a landscape panel turns it by 90 degrees.
     */
    fun rotationFor(natural: Pair<Int, Int>?, panelWidth: Int, panelHeight: Int): Int {
        val uprightScreen = natural == null || natural.first <= natural.second
        val uprightPanel = panelWidth < panelHeight
        return if (uprightScreen == uprightPanel) 0 else 1
    }

    private fun even(value: Double): Int = (value / 2).roundToInt() * 2
}
