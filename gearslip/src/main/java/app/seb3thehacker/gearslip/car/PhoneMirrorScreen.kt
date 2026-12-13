package app.seb3thehacker.gearslip.car

import android.annotation.SuppressLint
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.seb3thehacker.gearslip.R
import app.seb3thehacker.gearslip.TouchPoint
import app.seb3thehacker.gearslip.mirror.MirrorTouch
import app.seb3thehacker.gearslip.mirror.MirrorWakeLock
import app.seb3thehacker.gearslip.mirror.PhoneMirror
import app.seb3thehacker.gearslip.mirror.PhoneScreenFit
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first

/** What [CarApps.find] answers to for the phone mirror. */
internal const val MIRROR_ID = "mirror"

/** The Surface the mirror draws into, and its size in pixels. */
private class MirrorTarget(val surface: Surface, val width: Int, val height: Int)

/**
 * The phone's own screen, on the car, as one more car screen: the nav bar stays, and the phone
 * is fitted into the part of the frame the car really shows. Opening it starts the mirror
 * ([PhoneMirror]), through root Shizuku when it can and the phone's consent dialog otherwise;
 * leaving it ends the mirror. Ended from elsewhere (the notification, the driving lock, the
 * consent turned down), it goes back to where the driver came from.
 */
@SuppressLint("ClickableViewAccessibility")
@Composable
fun PhoneMirrorScreen() {
    val context = LocalContext.current
    val navigator = LocalCarNavigator.current
    // The car UI's own density: the mirror's own matters little, since it copies the phone.
    val density = (LocalDensity.current.density * 160).toInt()
    val state by PhoneMirror.state.collectAsState()
    val token by PhoneMirror.token.collectAsState()
    var target by remember { mutableStateOf<MirrorTarget?>(null) }
    // Four fingers on the picture leave, as Back does.
    val touch = remember { MirrorTouch(onFourFingers = { navigator.back() }) }

    fun live(t: MirrorTarget) {
        touch.start(context)
        // The phone takes the panel's shape, so the copy fills it.
        PhoneScreenFit.fit(context, t.width, t.height)
        MirrorWakeLock.acquire(context)
        PhoneMirror.launchPending(context)
    }

    // Leaving the screen ends the mirror.
    DisposableEffect(Unit) {
        onDispose {
            touch.stop()
            PhoneMirror.requestStop()
        }
    }

    // The knob moves around the phone; Back hands it to the nav bar, and turning back onto the
    // picture hands it to the phone again.
    val focusManager = LocalFocusManager.current
    val pictureFocus = remember { FocusRequester() }
    val handingOver = remember { booleanArrayOf(false) }
    val knob = remember {
        // As CarUi took it when this screen opened.
        PhoneKnob(
            // The phone's own screen, once the mirror is live.
            display = { if (PhoneMirror.active.value) android.view.Display.DEFAULT_DISPLAY else -1 },
            backToCar = !CarSettings.mirrorHidesNavBar.value,
        ) {
            // From the picture, the next stop is the nav bar. Focused first so the move starts
            // here rather than from wherever focus last was; the knob isn't the phone's meanwhile.
            handingOver[0] = true
            runCatching { pictureFocus.requestFocus() }
            val moved = runCatching { focusManager.moveFocus(FocusDirection.Next) }.getOrDefault(false)
            handingOver[0] = false
            if (!moved) focusManager.clearFocus()
        }
    }
    DisposableEffect(knob) {
        CarKeys.knobTaker = knob
        onDispose { if (CarKeys.knobTaker === knob) CarKeys.knobTaker = null }
    }

    // Ended from elsewhere once it had started: back to where the driver came from.
    LaunchedEffect(Unit) {
        PhoneMirror.state.dropWhile { it == PhoneMirror.State.OFF }.first { it == PhoneMirror.State.OFF }
        navigator.back()
    }

    // The Surface is there: start, through root Shizuku when it can, else ask on the phone.
    LaunchedEffect(target) {
        val t = target ?: return@LaunchedEffect
        if (PhoneMirror.canMirrorAsRoot()) {
            PhoneMirror.beginAsRoot(context, t.surface, t.width, t.height, density) { ok ->
                if (ok) live(t) else PhoneMirror.requestStart()
            }
        } else {
            PhoneMirror.requestStart()
        }
    }

    // The phone said yes: draw with its consent.
    LaunchedEffect(target, token) {
        val t = target ?: return@LaunchedEffect
        val consent = token ?: return@LaunchedEffect
        if (PhoneMirror.begin(consent, t.surface, t.width, t.height, density)) live(t)
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            // A stop for the knob, like any button: landing here hands it to the phone.
            .focusRequester(pictureFocus)
            .onFocusChanged { if (it.isFocused && !handingOver[0]) knob.toPhone() }
            .focusable(),
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) = Unit

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                            // The car screen keeps its size; the first size is the one to use.
                            if (target == null) target = MirrorTarget(holder.surface, width, height)
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            // Nothing left to draw into: let go before the Surface is gone.
                            target = null
                            PhoneMirror.requestStop()
                        }
                    })
                    setOnTouchListener { _, event ->
                        val points = List(event.pointerCount) { i ->
                            TouchPoint(event.getPointerId(i), event.getX(i), event.getY(i))
                        }
                        touch.handle(context, event.actionMasked, event.actionIndex, points)
                        true
                    }
                }
            },
        )
        if (state != PhoneMirror.State.LIVE) {
            Text(
                stringResource(R.string.mirror_asking),
                Modifier.align(Alignment.Center).padding(32.dp),
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
        }
    }
}
