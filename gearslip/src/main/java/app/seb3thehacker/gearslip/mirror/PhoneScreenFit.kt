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
 * While the phone is shared, gives its screen the shape of the car's mirror panel with
 * `wm size`, so the copy fills the panel instead of sitting between black bars. The phone itself
 * shows the bars meanwhile. Needs Shizuku: the shell may run `wm size`, no root needed.
 *
 * A phone left at the wrong size is the one thing that must not happen, so what to put back is
 * saved before the size changes, and put back when sharing ends however it ends
 * ([PhoneMirror.end]). If Gearslip dies first, or Shizuku does, it's put back the next time
 * Shizuku is up and nothing is shared ([recover], from [ShizukuSetup.refresh]).
 *
 * Touch needs nothing special: the phone's size as Gearslip reads it ([PhoneMirror.phoneSize])
 * and the coordinates touches are injected in both follow the new size.
 */
internal object PhoneScreenFit {

    private val log = GearslipLog.tagged("screen-fit")

    private const val PREFS = "gearslip_screen_fit"

    /** What `wm size` gets to put the phone back: `reset`, or the driver's own override. */
    private const val KEY_RESTORE = "restore"

    private val main = Handler(Looper.getMainLooper())

    private var appContext: Context? = null

    /** This process changed the size, or is about to, and holds the shell for putting it back. Main thread. */
    private var applied = false

    /** A leftover size is being put back. Main thread. */
    private var recovering = false

    /** Bumped on [restore], so a fit still waiting for the shell is dropped. */
    @Volatile private var generation = 0

    /** Sharing went live into a [panelWidth] x [panelHeight] panel. Main thread. */
    fun fit(context: Context, panelWidth: Int, panelHeight: Int) {
        if (applied || panelWidth <= 0 || panelHeight <= 0) return
        if (ShizukuSetup.state.value != ShizukuSetup.State.READY) {
            log.i("Shizuku isn't ready, so the phone keeps its shape and the picture its bars")
            return
        }
        val app = context.applicationContext
        appContext = app
        applied = true
        val attempt = ++generation
        ShellBridge.acquire(app)
        ShellBridge.call { shell ->
            if (attempt != generation) return@call
            val sizes = WmSize.parse(shell.output("wm size"))
            if (sizes == null) {
                log.w("couldn't read the phone's size from wm size")
                return@call
            }
            val target = WmSize.fitted(sizes.current, panelWidth, panelHeight)
            if (target == sizes.current) {
                log.i("the phone already has the panel's shape (${target.first}x${target.second})")
                return@call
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
    }

    /** Sharing ended: the phone gets its own size back. Main thread. */
    fun restore() {
        generation++
        if (!applied) return
        applied = false
        val app = appContext ?: return
        // On the shell's thread, after any fit still running, so the saved size is there to read.
        ShellBridge.call { shell ->
            putBack(app, shell)
            ShellBridge.release()
        }
    }

    /**
     * Shizuku is up: if a size was left behind by a Gearslip or a Shizuku that died while
     * sharing, puts it back. Main thread.
     */
    fun recover(context: Context) {
        if (applied || recovering || PhoneMirror.active.value) return
        val app = context.applicationContext
        if (!prefs(app).contains(KEY_RESTORE)) return
        log.w("the phone was left sized for the car; putting its own size back")
        recovering = true
        ShellBridge.acquire(app)
        ShellBridge.call { shell ->
            putBack(app, shell)
            ShellBridge.release()
            main.post { recovering = false }
        }
    }

    /** Shell thread. */
    private fun putBack(app: Context, shell: IShellService) {
        val prefs = prefs(app)
        val restore = prefs.getString(KEY_RESTORE, null) ?: return
        val code = runCatching { shell.run("wm size $restore") }.getOrDefault(-1)
        log.i("wm size $restore: exit $code")
        if (code == 0) prefs.edit().remove(KEY_RESTORE).commit()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/** Reading `wm size` and working out the size that fits the car. Sizes are width to height. */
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

    private fun even(value: Double): Int = (value / 2).roundToInt() * 2
}
