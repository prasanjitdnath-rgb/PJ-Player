package com.pj.player

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

/** Shown in the album-art square when a song has no picture: pulsing rings and dancing bars. */
@Composable
fun AnimatedArt(playing: Boolean) {
    var t by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(playing) {   // stands still while paused
        var last = withFrameMillis { it }
        while (playing) withFrameMillis { t += (it - last) / 1000f; last = it }
    }
    val blue = Color(0xFF5FC8F5)
    val purple = Color(0xFF7B45E0)
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF0A0E22), Color(0xFF26124D)))), Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val c = Offset(size.width / 2, size.height * 0.43f)
            val r = size.width * 0.17f
            for (k in 0..2) {
                val phase = (t * 0.4f + k / 3f) % 1f
                drawCircle(blue.copy(alpha = 0.35f * (1 - phase)), r * (1f + phase * 1.4f), c, style = Stroke(2.dp.toPx()))
            }
            drawCircle(Brush.linearGradient(listOf(Color(0xFF3A6BE0), purple), Offset(c.x - r, c.y - r), Offset(c.x + r, c.y + r)), r, c)
            val n = 28
            val w = size.width * 0.9f / n
            for (i in 0 until n) {
                val h = size.height * (0.05f + 0.045f * (1 + sin(t * 5f + i * 0.45f) * sin(t * 1.3f + i * 0.2f + PI.toFloat() / 3)))
                drawRoundRect(Brush.verticalGradient(listOf(blue, purple), size.height * 0.94f - h, size.height * 0.94f),
                    Offset(size.width * 0.05f + i * w, size.height * 0.94f - h), Size(w * 0.62f, h), CornerRadius(w))
            }
        }
        Icon(Icons.Default.MusicNote, null, Modifier.align(androidx.compose.ui.BiasAlignment(0f, -0.14f)).size(64.dp), tint = Color.White)
    }
}
