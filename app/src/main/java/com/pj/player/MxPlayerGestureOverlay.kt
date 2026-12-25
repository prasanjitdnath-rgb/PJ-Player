package com.pj.player

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BrightnessMedium
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt

enum class VideoScale(val label: String) {
    FIT("Fit"), STRETCH("Stretch"), CROP("Crop"), ORIGINAL("100%")
}

private data class Ripple(val id: Int, val at: Offset, val forward: Boolean)

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

fun formatTime(ms: Long): String {
    val s = (ms.coerceAtLeast(0) / 1000)
    return "%02d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60)
}

/**
 * Full-screen transparent gesture layer + HUD (brightness / volume bars, seek preview,
 * double-tap ripples, zoom label). While [locked], only single taps are reported.
 *
 * @param onPinchProgress live pinch factor (1f = none) so the host can scale the video smoothly
 *                        while fingers are down; it is reset to 1f on release together with
 *                        [onScaleChange] when the gesture crossed the threshold.
 */
@Composable
fun MxPlayerGestureOverlay(
    modifier: Modifier = Modifier,
    locked: Boolean,
    videoScale: VideoScale,
    positionMs: () -> Long,
    durationMs: () -> Long,
    onSeekTo: (Long) -> Unit,
    onTap: () -> Unit,
    onDoubleTapSeek: (forward: Boolean) -> Unit,
    onHold: (Boolean) -> String?,
    onPinchProgress: (Float) -> Unit,
    onScaleChange: (VideoScale) -> Unit,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val audio = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    var brightnessHud by remember { mutableStateOf<Float?>(null) }
    var volumeHud by remember { mutableStateOf<Float?>(null) }
    var seekHud by remember { mutableStateOf<String?>(null) }
    var zoomHud by remember { mutableStateOf<String?>(null) }
    var holdHud by remember { mutableStateOf<String?>(null) }
    val ripples = remember { mutableStateListOf<Ripple>() }
    var rippleId by remember { mutableIntStateOf(0) }

    // Hide HUDs shortly after the gesture ends.
    var hideTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(hideTick) {
        if (hideTick == 0) return@LaunchedEffect
        kotlinx.coroutines.delay(700)
        brightnessHud = null; volumeHud = null; zoomHud = null
    }

    val currentScale by rememberUpdatedState(videoScale)

    Box(
        modifier
            .fillMaxSize()
            .pointerInput(locked) {
                detectTapGestures(
                    onTap = { onTap() },
                    onLongPress = { if (!locked) holdHud = onHold(true) },
                    onPress = {
                        tryAwaitRelease()   // also returns when the gesture turns into a swipe
                        holdHud = null
                        onHold(false)
                    },
                    onDoubleTap = { p ->
                        if (locked) return@detectTapGestures
                        val forward = p.x > size.width / 2f
                        onDoubleTapSeek(forward)
                        ripples += Ripple(rippleId++, p, forward)
                    },
                )
            }
            // Declared last => sees events first => can consume drags so taps don't fire.
            .pointerInput(locked) {
                if (locked) return@pointerInput
                val slop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var mode = 0 // 0 undecided, 1 seek, 2 brightness, 3 volume, 4 pinch
                    var total = Offset.Zero
                    var zoom = 1f
                    var startPos = 0L
                    var targetPos = 0L
                    var brightness = 0.5f
                    var volume = 0.5f
                    val maxVol = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.size >= 2) {
                            if (mode != 4) { mode = 4; seekHud = null }
                            zoom *= event.calculateZoom()
                            onPinchProgress(zoom)
                            event.changes.forEach { it.consume() }
                        } else if (mode != 4 && pressed.size == 1) {
                            val change = pressed[0]
                            val d = change.positionChange()
                            total += d
                            if (mode == 0 && total.getDistance() > slop) {
                                mode = when {
                                    abs(total.x) > abs(total.y) -> 1
                                    down.position.x < size.width / 2f -> 3   // left half = volume
                                    else -> 2                                 // right half = brightness
                                }
                                when (mode) {
                                    1 -> startPos = positionMs()
                                    2 -> brightness = currentBrightness(activity, context)
                                    3 -> volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVol
                                }
                            }
                            when (mode) {
                                1 -> {
                                    val dur = durationMs()
                                    val delta = (total.x / size.width * 120_000f).toLong() // full width ≈ 2 min
                                    targetPos = (startPos + delta).coerceIn(0L, if (dur > 0) dur else Long.MAX_VALUE)
                                    val rel = (targetPos - startPos) / 1000
                                    seekHud = "${formatTime(targetPos)}  [${if (rel >= 0) "+" else "-"}${abs(rel)}s]"
                                    change.consume()
                                }
                                2 -> {
                                    brightness = (brightness - d.y / size.height * 1.2f).coerceIn(0.02f, 1f)
                                    activity?.window?.let { w ->
                                        w.attributes = w.attributes.apply { screenBrightness = brightness }
                                    }
                                    brightnessHud = brightness
                                    change.consume()
                                }
                                3 -> {
                                    volume = (volume - d.y / size.height * 1.2f).coerceIn(0f, 1f)
                                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, (volume * maxVol).roundToInt(), 0)
                                    volumeHud = volume
                                    change.consume()
                                }
                            }
                        }
                    } while (event.changes.any { it.pressed })

                    when (mode) {
                        1 -> { onSeekTo(targetPos); seekHud = null }
                        4 -> {
                            val all = VideoScale.entries
                            val idx = all.indexOf(currentScale)
                            val next = when {
                                zoom > 1.12f -> all[(idx + 1).coerceAtMost(all.lastIndex)]
                                zoom < 0.88f -> all[(idx - 1).coerceAtLeast(0)]
                                else -> currentScale
                            }
                            onPinchProgress(1f)
                            if (next != currentScale) onScaleChange(next)
                            zoomHud = next.label
                        }
                    }
                    hideTick++
                }
            }
    ) {
        holdHud?.let {
            androidx.compose.material3.Text(
                it,
                Modifier.align(Alignment.TopStart).safeDrawingPadding().padding(16.dp)
                    .background(Color(0x99000000), androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                color = Color.White,
                fontSize = 14.sp,
            )
        }
        // Brightness bar (left)
        AnimatedVisibility(brightnessHud != null, Modifier.align(Alignment.CenterEnd).padding(end = 32.dp)) {
            VerticalLevel(Icons.Default.BrightnessMedium, brightnessHud ?: 0f)
        }
        // Volume bar (right)
        AnimatedVisibility(volumeHud != null, Modifier.align(Alignment.CenterStart).padding(start = 32.dp)) {
            VerticalLevel(Icons.AutoMirrored.Filled.VolumeUp, volumeHud ?: 0f)
        }
        // Seek preview (center)
        AnimatedVisibility(seekHud != null, Modifier.align(Alignment.Center)) {
            HudPill(seekHud ?: "", 26)
        }
        // Zoom label
        AnimatedVisibility(zoomHud != null, Modifier.align(Alignment.TopCenter).padding(top = 72.dp)) {
            HudPill(zoomHud ?: "", 18)
        }
        // Double-tap ripples
        ripples.forEach { r ->
            key(r.id) { RippleFeedback(r, this) { ripples.remove(r) } }
        }
    }
}

private fun currentBrightness(activity: Activity?, context: Context): Float {
    val w = activity?.window?.attributes?.screenBrightness ?: -1f
    if (w >= 0f) return w
    return runCatching {
        Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
    }.getOrDefault(0.5f)
}

@Composable
private fun VerticalLevel(icon: androidx.compose.ui.graphics.vector.ImageVector, level: Float) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("${(level * 100).roundToInt()}", color = Color.White, fontSize = 14.sp)
        Box(
            Modifier.width(8.dp).height(150.dp).clip(RoundedCornerShape(4.dp)).background(Color.White.copy(alpha = 0.25f)),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Box(Modifier.fillMaxWidth().fillMaxHeight(level.coerceIn(0f, 1f)).background(Pj.blue))
        }
        Icon(icon, null, tint = Color.White)
    }
}

@Composable
private fun HudPill(text: String, sizeSp: Int) {
    Box(Modifier.clip(RoundedCornerShape(12.dp)).background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 20.dp, vertical = 10.dp)) {
        Text(text, color = Color.White, fontSize = sizeSp.sp)
    }
}

@Composable
private fun RippleFeedback(r: Ripple, scope: BoxScope, onDone: () -> Unit) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) { progress.animateTo(1f, tween(550)); onDone() }
    with(scope) {
        Canvas(Modifier.fillMaxSize()) {
            drawCircle(
                color = Color.White.copy(alpha = 0.28f * (1f - progress.value)),
                radius = 40.dp.toPx() + 120.dp.toPx() * progress.value,
                center = r.at,
            )
        }
        Row(
            Modifier.offset { IntOffset((r.at.x - 40.dp.toPx()).roundToInt(), (r.at.y - 24.dp.toPx()).roundToInt()) }
                .width(80.dp),
            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
        ) {
            val a = 1f - progress.value
            if (!r.forward) Icon(Icons.Default.FastRewind, null, tint = Color.White.copy(alpha = a))
            Text("10s", color = Color.White.copy(alpha = a), fontSize = 16.sp)
            if (r.forward) Icon(Icons.Default.FastForward, null, tint = Color.White.copy(alpha = a))
        }
    }
}
