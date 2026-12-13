package app.seb3thehacker.gearslip.mirror

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import app.seb3thehacker.gearslip.GearslipLog

/**
 * Keeps the phone's screen on while it's shared, so the car doesn't go black when the phone's
 * screen timeout runs out: the phone is in a holder, nobody touches it, and touches from the car
 * don't count as using it. A window flag can't do this, since Gearslip steps aside into the
 * background while the phone is shared, and another app is on top.
 *
 * The screen may still dim after the timeout; the copy on the car doesn't, since dimming only
 * turns down the phone's backlight. If the screen was off, it comes on. The power button still
 * turns it off.
 *
 * Nothing to clean up after a crash: Android lets go of a wake lock when its process dies.
 */
internal object MirrorWakeLock {

    private val log = GearslipLog.tagged("mirror")

    private var lock: PowerManager.WakeLock? = null

    /** Sharing went live. Main thread. */
    @SuppressLint("WakelockTimeout") // held for as long as sharing lasts, released in [release]
    fun acquire(context: Context) {
        if (lock != null) return
        val power = context.applicationContext.getSystemService(PowerManager::class.java) ?: return
        @Suppress("DEPRECATION") // the only way for an app to keep the screen on without a window of its own
        val flags = PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP
        lock = runCatching { power.newWakeLock(flags, "gearslip:mirror").apply { setReferenceCounted(false); acquire() } }
            .onFailure { log.e("couldn't keep the screen on while sharing", it) }
            .getOrNull()
        if (lock != null) log.i("keeping the phone's screen on while it's shared")
    }

    /** Sharing ended. Main thread. */
    fun release() {
        val held = lock ?: return
        lock = null
        runCatching { if (held.isHeld) held.release() }
        log.i("the phone's screen may turn off again")
    }
}
