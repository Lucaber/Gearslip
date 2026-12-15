package app.seb3thehacker.gearslip.shizuku

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import androidx.annotation.Keep
import kotlin.system.exitProcess

/**
 * Runs in a process Shizuku starts as the shell user, so a command here has the same powers it
 * would have typed over adb. Nothing in this class may touch the rest of Gearslip: it lives in a
 * different process, with a different user, and only sees what it's handed.
 *
 * Besides commands, it puts phone apps on the car screen (issue #124). An ordinary app may only
 * show its own activities on a display it creates; the shell may create a trusted display that
 * any app can be started on, the way scrcpy's new-display mode works. The app then draws at the
 * car's own size instead of being a copy of the phone's screen.
 */
@Keep
class ShellService() : IShellService.Stub() {

    private var context: Context? = null

    /** Shizuku 13 passes a context when the class has this constructor. */
    @Keep
    constructor(context: Context) : this() {
        this.context = context
    }

    private val displays = mutableMapOf<Int, VirtualDisplay>()

    /** A screen wake lock for each phone-app display, see [keepAwake]. Guarded by [displays]. */
    private val awake = mutableMapOf<Int, PowerManager.WakeLock>()

    override fun destroy() {
        stopAudio()
        stopGuidance()
        stopAlerts()
        displays.values.forEach { runCatching { it.release() } }
        awake.values.forEach { runCatching { it.release() } }
        exitProcess(0)
    }

    override fun run(command: String): Int = exec(command).first

    override fun output(command: String): String = exec(command).second

    @SuppressLint("WrongConstant")
    override fun createDisplay(surface: Surface, width: Int, height: Int, densityDpi: Int): Int {
        val base = context ?: return -1
        return runCatching {
            // The display service checks the caller's package against its uid, which is the shell's.
            val manager = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
                .apply { isAccessible = true }
                .newInstance(ShellContext(base))
            val display = manager.createVirtualDisplay("gearslip-phone-app", width, height, densityDpi, surface, DISPLAY_FLAGS)
            val id = display.display.displayId
            val lock = keepAwake(base, id)
            showKeyboardHere(id)
            synchronized(displays) {
                displays[id] = display
                lock?.let { awake[id] = it }
            }
            id
        }.getOrElse {
            System.err.println("gearslip shell: createDisplay failed: $it")
            -1
        }
    }

    /**
     * Mirrors the phone's screen with the secure flag on, which lets windows marked FLAG_SECURE
     * (banking, password managers, some messengers) draw into it instead of going black. Android
     * reserves that for holders of CAPTURE_SECURE_VIDEO_OUTPUT, which the shell user lacks and
     * root passes, so this only runs when Shizuku was started as root. Auto-mirror without a
     * MediaProjection token likewise needs CAPTURE_VIDEO_OUTPUT, so no consent dialog appears.
     */
    override fun createMirror(surface: Surface, width: Int, height: Int, densityDpi: Int): Int {
        if (android.os.Process.myUid() != ROOT_UID) {
            System.err.println("gearslip shell: createMirror needs root, running as ${android.os.Process.myUid()}")
            return -1
        }
        val base = context ?: return -1
        return runCatching {
            // Root has no package of its own; the display service lets root through on any name.
            val manager = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
                .apply { isAccessible = true }
                .newInstance(ShellContext(base))
            val display = manager.createVirtualDisplay("gearslip-mirror", width, height, densityDpi, surface, MIRROR_FLAGS)
            val id = display.display.displayId
            synchronized(displays) { displays[id] = display }
            id
        }.getOrElse {
            System.err.println("gearslip shell: createMirror failed: $it")
            -1
        }
    }

    override fun launch(component: String, displayId: Int): Int =
        exec("am start --display $displayId -f 0x10000000 -n ${quote(component)}").first

    override fun topPackage(displayId: Int): String? {
        // Each display's block starts "Display #N"; its resumed activity names the package.
        var inDisplay = false
        for (line in exec("dumpsys activity activities").second.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("Display #")) {
                inDisplay = trimmed.startsWith("Display #$displayId ") || trimmed == "Display #$displayId"
                continue
            }
            if (!inDisplay) continue
            if (trimmed.startsWith("mResumedActivity") || trimmed.startsWith("topResumedActivity") || trimmed.startsWith("ResumedActivity")) {
                return Regex("""\s([\w.]+)/""").find(trimmed)?.groupValues?.get(1)
            }
        }
        return null
    }

    override fun injectMotion(event: MotionEvent, displayId: Int) {
        inject(event, displayId)
        event.recycle()
    }

    override fun injectKey(event: KeyEvent, displayId: Int) {
        inject(event, displayId)
    }

    override fun releaseDisplay(displayId: Int) {
        val (display, lock) = synchronized(displays) { displays.remove(displayId) to awake.remove(displayId) }
        runCatching { lock?.takeIf { it.isHeld }?.release() }
        display?.let { runCatching { it.release() } }
    }

    /**
     * Has the phone's keyboard open on a phone-app display instead of on the phone. Android only
     * shows a keyboard on a display that also gets the launcher and system bars; any other display
     * hands it to the phone's own screen, where nobody in the car sees it. The shell may change
     * that one display's keyboard policy to local, the way scrcpy's new-display mode does.
     */
    private fun showKeyboardHere(displayId: Int) {
        runCatching {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "window")
            val wm = Class.forName("android.view.IWindowManager\$Stub")
                .getMethod("asInterface", android.os.IBinder::class.java)
                .invoke(null, binder)
            wm.javaClass.getMethod("setDisplayImePolicy", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(wm, displayId, DISPLAY_IME_POLICY_LOCAL)
        }.onFailure {
            System.err.println("gearslip shell: couldn't put the keyboard on display $displayId: $it")
        }
    }

    /**
     * Keeps a phone-app display awake while the phone's own screen is off. The display has a
     * display group of its own, and Android gives each group its own power state with its own
     * screen timeout: nothing on the phone counts as using it, so once the timeout ran out the
     * display went to sleep along with the phone's screen and the car turned black. A screen wake
     * lock bound to the display keeps only its group awake, so the phone's screen still turns off
     * on time. The hidden overload with a display id came in Android 13; on Android 12 the
     * display keeps the old behaviour. Android lets go of the lock if this process dies.
     */
    private fun keepAwake(base: Context, displayId: Int): PowerManager.WakeLock? = runCatching {
        val power = base.getSystemService(PowerManager::class.java)
        @Suppress("DEPRECATION") // the level an app holds to keep a screen on without a window
        val level = PowerManager.SCREEN_BRIGHT_WAKE_LOCK
        val lock = PowerManager::class.java
            .getMethod("newWakeLock", Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType)
            .invoke(power, level, "gearslip:phone-app", displayId) as PowerManager.WakeLock
        lock.setReferenceCounted(false)
        lock.acquire()
        lock
    }.getOrElse {
        System.err.println("gearslip shell: couldn't keep display $displayId awake: $it")
        null
    }

    /**
     * The phone's sound for the car's music channel, taken the way Android Auto takes it: an audio
     * policy whose mix matches [CAR_USAGES] and loops it back to be recorded instead of played.
     * Android gives a mix like that unit gain, so the car gets it at full level whatever the
     * phone's volume is, and the car's own knob sets how loud it plays. Unlike playback capture,
     * no app can opt out of it, so music from Spotify reaches the car too. Ringtones, alarms and
     * calls stay with the phone.
     */
    private val audioLoop = Loop("audio", CAR_USAGES)

    override fun startAudio(sampleRate: Int, channels: Int): ParcelFileDescriptor? = audioLoop.start(sampleRate, channels)

    override fun stopAudio() = audioLoop.stop()

    override fun audioError(): String? = audioLoop.error

    /**
     * Starts [r], or releases it and throws. A recorder that builds can still fail to start: it
     * then stays stopped rather than throwing, so the state is checked after.
     */
    private fun started(r: AudioRecord): AudioRecord = try {
        check(r.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord didn't initialize" }
        ownIdentity { r.startRecording() }
        check(r.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "AudioRecord didn't start recording" }
        r
    } catch (t: Throwable) {
        r.release()
        throw t
    }

    /**
     * Navigation voice on its own, the way Android Auto takes it: an audio policy whose one mix
     * matches the navigation-guidance usage and loops it back to be recorded instead of played.
     * Matching sound leaves the phone's speaker while the policy is registered; anything else
     * plays as before.
     */
    private val guidanceLoop = Loop("guidance", intArrayOf(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE))

    /**
     * Notification and system sounds on their own, for the car's directions channel: there the
     * car turns the music down under them and plays them at its own directions volume. In the
     * music they'd come at full level, much louder than any song.
     */
    private val alertsLoop = Loop("alerts", ALERT_USAGES)

    override fun startGuidance(sampleRate: Int, channels: Int): ParcelFileDescriptor? = guidanceLoop.start(sampleRate, channels)

    override fun stopGuidance() = guidanceLoop.stop()

    override fun guidanceError(): String? = guidanceLoop.error

    override fun startAlerts(sampleRate: Int, channels: Int): ParcelFileDescriptor? = alertsLoop.start(sampleRate, channels)

    override fun stopAlerts() = alertsLoop.stop()

    override fun alertsError(): String? = alertsLoop.error

    /** A loop-back recording of [usages] through an audio policy of its own, piped to the app. */
    private inner class Loop(private val name: String, private val usages: IntArray) {
        @Volatile private var record: AudioRecord? = null
        @Volatile private var policy: Any? = null
        /** Why the last [start] returned null, or null when it didn't. */
        @Volatile var error: String? = null
            private set

        @SuppressLint("MissingPermission", "WrongConstant")
        fun start(sampleRate: Int, channels: Int): ParcelFileDescriptor? {
            stop()
            error = null
            val base = context ?: return null.also { error = "the shell service has no context" }
            return runCatching {
                val shell = ShellContext(base)
                val mask = if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(mask)
                    .build()
                val loop = registerLoopback(shell, usages, format)
                policy = loop.policy
                val chunk = sampleRate / 50 * channels * 2
                val buffer = maxOf(AudioRecord.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT), chunk * 8)
                val r = started(ownIdentity { loopbackRecord(shell, loop, format, buffer) })
                record = r
                pipe(r, chunk)
            }.getOrElse {
                // A reflected call's own failure, not the wrapper reflection puts around it.
                val cause = (it as? java.lang.reflect.InvocationTargetException)?.targetException ?: it
                System.err.println("gearslip shell: starting $name failed: $cause")
                error = cause.toString()
                stop()
                null
            }
        }

        fun stop() {
            record?.let { r ->
                record = null
                runCatching { r.stop() }
                r.release()
            }
            policy?.let {
                policy = null
                // Unregistered, the sound plays on the phone again.
                unregisterPolicy(it)
            }
        }

        /** Copies [r] into a pipe on a thread of its own for as long as it's the one recording. */
        private fun pipe(r: AudioRecord, chunk: Int): ParcelFileDescriptor {
            val (read, write) = ParcelFileDescriptor.createPipe()
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                val buffer = ByteArray(chunk)
                ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
                    runCatching {
                        while (record === r) {
                            val n = r.read(buffer, 0, buffer.size)
                            if (n < 0) break
                            if (n > 0) out.write(buffer, 0, n)
                        }
                    }
                }
                if (record === r) stop()
            }, "gearslip-shell-$name").apply { isDaemon = true; start() }
            return read
        }
    }

    /** A registered audio policy and its one loop-back mix. */
    private class Loopback(val mixClass: Class<*>, val mix: Any, val policyClass: Class<*>, val policy: Any)

    /**
     * Registers an audio policy with one mix that takes sound of any of [usages] off the phone's
     * output and loops it back to be recorded. Only a caller with MODIFY_AUDIO_ROUTING may, which
     * the shell holds. Every class involved is a system API, so it's all reached by reflection.
     */
    @SuppressLint("PrivateApi")
    private fun registerLoopback(shell: Context, usages: IntArray, format: AudioFormat): Loopback {
        val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val ruleBuilder = ruleBuilderClass.getConstructor().newInstance()
        val addRule = ruleBuilderClass.getMethod("addRule", AudioAttributes::class.java, Int::class.javaPrimitiveType)
        val matchUsage = ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
        for (usage in usages) {
            addRule.invoke(ruleBuilder, AudioAttributes.Builder().setUsage(usage).build(), matchUsage)
        }
        val rule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder)

        val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
        val mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val mixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(rule)
        mixBuilderClass.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, format)
        mixBuilderClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType)
            .invoke(mixBuilder, mixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null))
        val mix = mixBuilderClass.getMethod("build").invoke(mixBuilder)!!

        val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
        val policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        val policyBuilder = policyBuilderClass.getConstructor(Context::class.java).newInstance(shell)
        policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, mix)
        val policy = policyBuilderClass.getMethod("build").invoke(policyBuilder)!!

        val audio = shell.getSystemService(AudioManager::class.java)
        val result = AudioManager::class.java.getMethod("registerAudioPolicy", policyClass).invoke(audio, policy) as Int
        check(result == 0) { "registerAudioPolicy returned $result" }
        return Loopback(mixClass, mix, policyClass, policy)
    }

    private fun unregisterPolicy(policy: Any?) {
        policy ?: return
        runCatching {
            val audio = (context ?: return@runCatching).getSystemService(AudioManager::class.java)
            AudioManager::class.java.getMethod("unregisterAudioPolicy", policy.javaClass).invoke(audio, policy)
        }.onFailure { System.err.println("gearslip shell: unregisterAudioPolicy failed: $it") }
    }

    /**
     * The recorder for a loop-back mix, made the way AudioPolicy.createAudioRecordSink makes it,
     * but with the shell's own context (an app_process has no application for the default
     * attribution). Falls back to createAudioRecordSink if a hidden method is missing.
     */
    @SuppressLint("MissingPermission", "WrongConstant")
    private fun loopbackRecord(shell: Context, loop: Loopback, format: AudioFormat, bufferBytes: Int): AudioRecord = runCatching {
        val address = loop.mixClass.getMethod("getRegistration").invoke(loop.mix) as String
        val attributes = AudioAttributes.Builder()
        AudioAttributes.Builder::class.java.getMethod("setInternalCapturePreset", Int::class.javaPrimitiveType)
            .invoke(attributes, REMOTE_SUBMIX)
        val addTag = AudioAttributes.Builder::class.java.getMethod("addTag", String::class.java)
        addTag.invoke(attributes, "addr=$address")
        addTag.invoke(attributes, "fixedVolume")
        val builder = AudioRecord.Builder()
            .setContext(shell)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
        AudioRecord.Builder::class.java.getMethod("setAudioAttributes", AudioAttributes::class.java)
            .invoke(builder, attributes.build())
        builder.build()
    }.getOrElse {
        System.err.println("gearslip shell: own loop-back recorder failed ($it), using the policy's")
        loop.policyClass.getMethod("createAudioRecordSink", loop.mixClass).invoke(loop.policy, loop.mix) as AudioRecord
    }

    private fun inject(event: InputEvent, displayId: Int) {
        runCatching {
            InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(event, displayId)
            val input = inputManager
            input.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
                .invoke(input, event, INJECT_ASYNC)
        }.onFailure { System.err.println("gearslip shell: inject failed: $it") }
    }

    /** InputManagerGlobal from Android 14, InputManager before it. */
    private val inputManager: Any by lazy {
        runCatching { Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)!! }
            .getOrElse { Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null)!! }
    }

    private fun exec(command: String): Pair<Int, String> {
        val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader().readText()
        return process.waitFor() to out
    }

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /**
     * Runs [block] as this process rather than as the app that called into it. Gearslip's request
     * reaches here over Binder, and a recorder made inside it was attributed to the app's uid with
     * the shell's package, which AudioFlinger refuses. A shell service never noticed, since the
     * shell is the uid it claims. A service Shizuku started as root did (Pixel 8 Pro, Android 17).
     */
    private inline fun <T> ownIdentity(block: () -> T): T {
        val token = android.os.Binder.clearCallingIdentity()
        try {
            return block()
        } finally {
            android.os.Binder.restoreCallingIdentity(token)
        }
    }

    /** Answers to the shell's package, which is what the shell user's uid belongs to. */
    private class ShellContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName() = SHELL
        override fun getOpPackageName() = SHELL
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(SHELL_UID).setPackageName(SHELL).build()
        override fun getApplicationContext(): Context = this
    }

    private companion object {
        const val SHELL = "com.android.shell"
        const val SHELL_UID = 2000
        const val INJECT_ASYNC = 0

        /** MediaRecorder.AudioSource.REMOTE_SUBMIX, a system-only source. */
        const val REMOTE_SUBMIX = 8

        /**
         * What goes into the music: everything an app may play but navigation voice and
         * notification sounds, which have policies of their own for the directions channel,
         * ringtones and alarms, which stay on the phone (the car rings over Bluetooth for a call
         * already), and calls (VoIP and its ringback), which stay with the phone too.
         */
        val CAR_USAGES = intArrayOf(
            AudioAttributes.USAGE_UNKNOWN,
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_GAME,
            AudioAttributes.USAGE_ASSISTANT,
            AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY,
        )

        /**
         * Notification and system sounds, for the directions channel. The deprecated notification
         * usages are folded into USAGE_NOTIFICATION by Android, so that one rule covers them.
         */
        val ALERT_USAGES = intArrayOf(
            AudioAttributes.USAGE_NOTIFICATION,
            AudioAttributes.USAGE_NOTIFICATION_EVENT,
            AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
        )

        // DisplayManager's flags, several of them hidden: public, own content only, supports
        // touch, rotates with content, destroys its apps when released, trusted, its own display
        // group, always unlocked, and no touch feedback.
        const val DISPLAY_FLAGS = (1 shl 0) or (1 shl 3) or (1 shl 6) or (1 shl 7) or (1 shl 8) or
            (1 shl 10) or (1 shl 11) or (1 shl 12) or (1 shl 13)

        const val ROOT_UID = 0

        /** WindowManager.DISPLAY_IME_POLICY_LOCAL: the display shows its own keyboard. */
        const val DISPLAY_IME_POLICY_LOCAL = 0

        /** A copy of the phone's display that secure windows may draw into. */
        const val MIRROR_FLAGS = DisplayManager.VIRTUAL_DISPLAY_FLAG_SECURE or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
    }
}
