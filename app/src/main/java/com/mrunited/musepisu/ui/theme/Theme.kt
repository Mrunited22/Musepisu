package com.mrunited.musepisu.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val NavyBg = Color(0xFF0B1120)
val NavyCard = Color(0xFF131C31)
val NavyCardInner = Color(0xFF0F172A)
val NavyBorder = Color(0xFF233252)
val GoldAccent = Color(0xFFFACC15)
val AmberOrange = Color(0xFFF59E0B)
val CoralOrange = Color(0xFFEA580C)
val TextPrimary = Color(0xFFF8FAFC)
val TextSecondary = Color(0xFF94A3B8)

private val OnepisuColors = darkColorScheme(
    primary = GoldAccent,
    onPrimary = Color(0xFF0F172A),
    secondary = AmberOrange,
    background = NavyBg,
    surface = NavyCard,
    onBackground = TextPrimary,
    onSurface = TextPrimary
)

@Composable
fun OnepisuTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = OnepisuColors,
        content = content
    )
}
