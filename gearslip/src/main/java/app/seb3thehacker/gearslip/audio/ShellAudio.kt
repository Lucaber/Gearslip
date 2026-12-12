package app.seb3thehacker.gearslip.audio

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import app.seb3thehacker.gearslip.GearslipLog
import app.seb3thehacker.gearslip.car.CarSettings
import app.seb3thehacker.gearslip.car.DirectionsVoice
import app.seb3thehacker.gearslip.shizuku.IShellService
import app.seb3thehacker.gearslip.shizuku.ShellBridge
import app.seb3thehacker.gearslip.shizuku.ShizukuSetup
import kotlin.math.abs

/**
 * Music for the car recorded through Shizuku, as adb records it, instead of through
 * [AudioCaptureService]. The shell takes what the phone plays, as Android Auto does: there's no
 * consent dialog, apps that refuse playback capture (Spotify) are heard anyway, the phone goes
 * quiet by itself while it runs, and the sound comes at full level whatever the phone's volume.
 * Optional, and only with Shizuku running and allowed; anything that goes wrong falls back to the
 * usual capture.
 */
internal object ShellAudio {

    private val log = GearslipLog.tagged("audio")
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var reading = false
    @Volatile private var acquired = false

    /** The driver wants it and Shizuku can do it now. */
    fun available(context: Context): Boolean {
        if (!CarSettings.shizukuAudio.value) return false
        ShizukuSetup.init(context)
        ShizukuSetup.refresh()
        return ShizukuSetup.state.value == ShizukuSetup.State.READY
    }

    /** Starts recording; [onFailed] runs on the main thread if the shell can't. */
    fun start(context: Context, onFailed: () -> Unit) {
        if (reading) return
        reading = true
        acquired = true
        ShellBridge.acquire(context)
        val rate = CarAudio.sampleRate
        val channels = CarAudio.channels
        ShellBridge.call { shell ->
            val started = runCatching { shell.startAudio(rate, channels) }
            val pipe = started.getOrNull()
            if (pipe == null || !reading) {
                pipe?.close()
                if (reading) {
                    // A Pixel 8 Pro on Android 17 failed here every drive, and the log never said why.
                    val why = started.exceptionOrNull()?.toString()
                        ?: runCatching { shell.audioError() }.getOrElse { "can't ask the shell: $it" }
                        ?: "no reason given"
                    log.w("Shizuku couldn't record the phone's sound ($why) - asking for the usual capture instead")
                    stop()
                    main.post(onFailed)
                }
                return@call
            }
            pump(pipe, rate, channels)
            // The directions channel may be open already; if it opens later, it asks then.
            startGuidance(context)
        }
    }

    private fun pump(pipe: ParcelFileDescriptor, rate: Int, channels: Int) {
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buffer = ByteArray(CHUNK_BYTES)
            var peak = 0
            var loggedAt = System.currentTimeMillis()
            try {
                ParcelFileDescriptor.AutoCloseInputStream(pipe).use { input ->
                    log.i("recording the phone's sound through Shizuku at ${rate}Hz x$channels")
                    CarAudio.captureStarted()
                    while (reading) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (n == 0) continue
                        var i = 0
                        var chunkPeak = 0
                        while (i + 1 < n) {
                            val sample = (buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)
                            chunkPeak = maxOf(chunkPeak, abs(sample.toShort().toInt()))
                            i += 2
                        }
                        peak = maxOf(peak, chunkPeak)
                        CarAudio.deliver(buffer, n, peak / 32768f, sound = chunkPeak > 0)
                        val now = System.currentTimeMillis()
                        if (now - loggedAt >= LEVEL_LOG_MS) {
                            log.i("peak %.3f".format(peak / 32768f))
                            loggedAt = now
                            peak = 0
                        }
                    }
                }
            } catch (t: Throwable) {
                log.e("the Shizuku recording ended", t)
            } finally {
                CarAudio.captureStopped()
                if (reading) {
                    log.w("the Shizuku recording stopped by itself")
                    stop()
                }
            }
        }, "gearslip-shell-audio").apply { isDaemon = true; start() }
    }

    fun stop() {
        reading = false
        stopGuidance()
        if (!acquired) return
        acquired = false
        ShellBridge.call { runCatching { it.stopAudio() } }
        ShellBridge.release()
    }

    /**
     * A sound the shell takes off the phone's speaker for the car's directions channel, handed to
     * [DirectionsVoice] as [source]. Only while music goes through Shizuku and the car has a
     * directions channel; if it can't, nothing changes.
     */
    private class Feed(
        private val source: DirectionsVoice.Source,
        private val what: String,
        private val ifNot: String,
        private val startCall: (IShellService, Int, Int) -> ParcelFileDescriptor?,
        private val errorCall: (IShellService) -> String?,
        private val stopCall: (IShellService) -> Unit,
    ) {
        @Volatile private var on = false
        @Volatile private var acquired = false

        fun start(context: Context, rate: Int, channels: Int) {
            if (on) return
            on = true
            acquired = true
            ShellBridge.acquire(context)
            ShellBridge.call { shell ->
                val started = runCatching { startCall(shell, rate, channels) }
                val pipe = started.getOrNull()
                if (pipe == null || !on) {
                    pipe?.close()
                    if (on) {
                        val why = started.exceptionOrNull()?.toString()
                            ?: runCatching { errorCall(shell) }.getOrElse { "can't ask the shell: $it" }
                            ?: "no reason given"
                        log.w("Shizuku couldn't take $what ($why) - $ifNot")
                        stop()
                    }
                    return@call
                }
                log.i("sending $what to the car's directions channel at ${rate}Hz x$channels")
                Thread({
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                    val buffer = ByteArray(rate / 50 * channels * 2)
                    try {
                        ParcelFileDescriptor.AutoCloseInputStream(pipe).use { input ->
                            while (on) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                if (n > 0) DirectionsVoice.appVoice(source, buffer, n)
                            }
                        }
                    } catch (t: Throwable) {
                        log.e("$what stopped coming", t)
                    } finally {
                        DirectionsVoice.appVoiceEnded(source)
                        if (on) stop()
                    }
                }, "gearslip-shell-${source.name.lowercase()}").apply { isDaemon = true; start() }
            }
        }

        fun stop() {
            on = false
            if (!acquired) return
            acquired = false
            // Unregistered, the sound plays on the phone again.
            ShellBridge.call { runCatching { stopCall(it) } }
            ShellBridge.release()
        }
    }

    /** The map app's own voice, as Android Auto takes it; without it Gearslip speaks the turns itself. */
    private val mapVoice = Feed(
        DirectionsVoice.Source.MAP, "the map app's own voice", "Gearslip speaks the turns itself",
        { shell, rate, channels -> shell.startGuidance(rate, channels) }, { it.guidanceError() }, { it.stopGuidance() },
    )

    /** Notification and system sounds; without them they play on the phone. */
    private val alerts = Feed(
        DirectionsVoice.Source.ALERT, "notification sounds", "they play on the phone",
        { shell, rate, channels -> shell.startAlerts(rate, channels) }, { it.alertsError() }, { it.stopAlerts() },
    )

    /**
     * The map app's voice and notification sounds for the car's directions channel, where the car
     * turns the music down under them. A car whose directions go over the music channel instead
     * (see [CarSettings.directionsOverMusic]) gets the map app's voice only: notifications stay
     * on the phone rather than playing at full level in the music.
     */
    fun startGuidance(context: Context) {
        if (!reading) return
        val (rate, channels) = DirectionsVoice.sinkFormat() ?: return
        mapVoice.start(context, rate, channels)
        if (!CarSettings.directionsOverMusic.value) alerts.start(context, rate, channels)
    }

    fun stopGuidance() {
        mapVoice.stop()
        alerts.stop()
    }

    /** Whether music is recorded through Shizuku now, so the directions can be too. */
    val running: Boolean get() = reading

    private const val CHUNK_BYTES = 4096
    private const val LEVEL_LOG_MS = 3_000L
}
