package com.mrunited.musepisu.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.mrunited.musepisu.BuildConfig

// v1.4 tema pastel biru-peach, suasana dibalik dari Onepisu:
// peach di atas mengalir ke lavender lalu biru di bawah, kartu putih
// melayang rounded besar, aksen biru lembut + lavender/mint.
// Gradasi statis murah saja: tanpa animasi, tanpa blur, supaya
// perpindahan akun tetap cepat dan smooth.
val BgPastel = Color(0xFFFFE9DB)
val CardWhite = Color(0xFFFFFFFF)
val CardSoft = Color(0xFFF2F6FF)
val BorderSoft = Color(0xFFD9E4F5)
val AccentBlue = Color(0xFF4A7DE0)
val Lavender = Color(0xFF9B8CF2)
val MintSoft = Color(0xFF3DBE9B)
val WarmOrange = Color(0xFFE8833A)
val PeachDeep = Color(0xFFFF8F6B)
val TextPrimary = Color(0xFF26324D)
val TextSecondary = Color(0xFF5A6B8F)

// Gradasi latar dashboard & browser: peach -> lavender -> biru.
// Musepisu 2: gradasi dibalik (biru di atas -> peach di bawah) biar
// suasananya langsung beda, tetap pastel ringan yang sama.
val PastelGradient = Brush.verticalGradient(
    colors = if (BuildConfig.IS_SECOND) listOf(
        Color(0xFFD8E9FF),
        Color(0xFFF3E4F7),
        Color(0xFFFFDFC9)
    ) else listOf(
        Color(0xFFFFDFC9),
        Color(0xFFF3E4F7),
        Color(0xFFD8E9FF)
    )
)

private val MusepisuColors = lightColorScheme(
    primary = if (BuildConfig.IS_SECOND) MintSoft else AccentBlue,
    onPrimary = Color.White,
    secondary = Lavender,
    onSecondary = Color.White,
    tertiary = if (BuildConfig.IS_SECOND) AccentBlue else MintSoft,
    background = BgPastel,
    surface = CardWhite,
    surfaceVariant = CardSoft,
    onBackground = TextPrimary,
    onSurface = TextPrimary,
    onSurfaceVariant = TextSecondary,
    outline = BorderSoft
)

@Composable
fun OnepisuTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = MusepisuColors,
        content = content
    )
}
