package com.mrunited.musepisu.ui.theme

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.mrunited.musepisu.BuildConfig

/**
 * Mode gelap sederhana untuk kulit aplikasi saja (dashboard, toolbar
 * browser, overlay, dialog). Halaman web TIDAK dipaksa gelap, supaya
 * Muse/Google tetap tampil seperti aslinya.
 *
 * Warna di bawah berupa getter yang membaca state Compose: sekali
 * toggle berubah, semua layar yang memakai warna ini langsung
 * menggambar ulang tanpa restart aplikasi. Pastel terang tetap
 * default persis seperti sebelumnya.
 */
object AppTheme {
    var dark by mutableStateOf(false)
        private set

    fun init(context: Context, darkMode: Boolean) {
        dark = darkMode
        context.getSharedPreferences("musepisu_ui", Context.MODE_PRIVATE)
            .edit().putBoolean("dark_mode", darkMode).apply()
    }

    fun initFromPrefs(context: Context) {
        dark = context.getSharedPreferences("musepisu_ui", Context.MODE_PRIVATE)
            .getBoolean("dark_mode", false)
    }

    fun set(context: Context, darkMode: Boolean) = init(context, darkMode)
}

// v1.4 tema pastel biru-peach, suasana dibalik dari Onepisu:
// peach di atas mengalir ke lavender lalu biru di bawah, kartu putih
// melayang rounded besar, aksen biru lembut + lavender/mint.
// Gradasi statis murah saja: tanpa animasi, tanpa blur, supaya
// perpindahan akun tetap cepat dan smooth.
val BgPastel: Color
    get() = if (AppTheme.dark) Color(0xFF141826) else Color(0xFFFFE9DB)
val CardWhite: Color
    get() = if (AppTheme.dark) Color(0xFF202638) else Color(0xFFFFFFFF)
val CardSoft: Color
    get() = if (AppTheme.dark) Color(0xFF29304A) else Color(0xFFF2F6FF)
val BorderSoft: Color
    get() = if (AppTheme.dark) Color(0xFF3A4468) else Color(0xFFD9E4F5)
val AccentBlue: Color
    get() = if (AppTheme.dark) Color(0xFF7FA6F2) else Color(0xFF4A7DE0)
val Lavender = Color(0xFF9B8CF2)
val MintSoft = Color(0xFF3DBE9B)
val WarmOrange = Color(0xFFE8833A)
val PeachDeep = Color(0xFFFF8F6B)
val TextPrimary: Color
    get() = if (AppTheme.dark) Color(0xFFF2F5FF) else Color(0xFF26324D)
val TextSecondary: Color
    get() = if (AppTheme.dark) Color(0xFFB8C3DE) else Color(0xFF5A6B8F)

// Gradasi latar dashboard & browser: peach -> lavender -> biru.
// Musepisu 2: gradasi dibalik (biru di atas -> peach di bawah) biar
// suasananya langsung beda, tetap pastel ringan yang sama.
// Mode gelap: gradasi navy lembut dengan rasa warna yang sama.
val PastelGradient: Brush
    get() = if (AppTheme.dark) {
        Brush.verticalGradient(
            colors = if (BuildConfig.IS_SECOND) listOf(
                Color(0xFF101A33),
                Color(0xFF1D1B36),
                Color(0xFF2A1D2B)
            ) else listOf(
                Color(0xFF2A1D2B),
                Color(0xFF1D1B36),
                Color(0xFF101A33)
            )
        )
    } else {
        Brush.verticalGradient(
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
    }

@Composable
fun OnepisuTheme(content: @Composable () -> Unit) {
    val colors = if (AppTheme.dark) {
        darkColorScheme(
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
    } else {
        lightColorScheme(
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
    }
    MaterialTheme(
        colorScheme = colors,
        content = content
    )
}
