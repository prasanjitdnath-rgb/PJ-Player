package com.pj.player

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

object Pj {
    val blue = Color(0xFF6AA6FF)
    val accent2 = Color(0xFF6366F1)
    val folder = Color(0xFF3A3F4B)
    val card = Color(0xFF16181D)
    val circle = Color(0xCC11141A)
    val dim = Color(0xB3FFFFFF)
    val red = Color(0xFFF23F5D)
    val brand: Brush get() = Brush.linearGradient(listOf(blue, accent2))
}

@Composable
fun PjTheme(content: @Composable () -> Unit) {
    val bg = if (Prefs.amoled) Color.Black else Color(0xFF101318)
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Pj.blue, background = bg, surface = bg, surfaceVariant = Pj.card,
            onBackground = Color.White, onSurface = Color.White,
        ),
        content = content,
    )
}
