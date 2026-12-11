package com.pj.player

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

object Pj {
    val blue = Color(0xFF8A5CFF)        // accent (violet) — kept under the old name used across the UI
    val accent2 = Color(0xFF4C2FD0)
    val folder = Color(0xFF3B3566)
    val card = Color(0xFF14102B)
    val circle = Color(0xB3120C2E)
    val dim = Color(0xB3FFFFFF)
    val red = Color(0xFFF23F5D)
    val navy = Color(0xFF07041A)
    val brand: Brush get() = Brush.linearGradient(listOf(blue, accent2))
}

@Composable
fun PjTheme(content: @Composable () -> Unit) {
    val bg = if (Prefs.amoled) Color.Black else Pj.navy
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Pj.blue, background = bg, surface = bg, surfaceVariant = Pj.card,
            onBackground = Color.White, onSurface = Color.White,
        ),
    ) {
        // A Surface sets LocalContentColor to white; without it plain Text()/Icon() default to BLACK on a dark background.
        Surface(Modifier.fillMaxSize(), color = bg, contentColor = Color.White, content = content)
    }
}
