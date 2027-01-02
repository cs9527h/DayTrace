package io.daytrace.app

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.*
import java.util.Locale

private val LocalLanguage = staticCompositionLocalOf { Locale.SIMPLIFIED_CHINESE }
@Composable fun uiLocale(): Locale = LocalLanguage.current
@Composable fun tr(cn: String, tw: String, en: String): String = when (uiLocale()) {
    Locale.ENGLISH -> en
    Locale.TRADITIONAL_CHINESE -> tw
    else -> cn
}

/** Shared dimensions are optical. Hit areas stay at least 48dp where space permits. */
internal object JournalStyle {
    val pageInset = 16.dp
    val readingInset = 22.dp
    val photoGap = 4.dp
    val photoCorner = 12.dp
    val rail = 64.dp
    val groupInsets = androidx.compose.foundation.layout.PaddingValues(
        start = 20.dp, end = 20.dp, top = 18.dp, bottom = 8.dp)
    val rowHeight = 54.dp
    val panel = RoundedCornerShape(22.dp)
    val group = RoundedCornerShape(20.dp)
    val field = RoundedCornerShape(14.dp)
    // Deep enough to read as text on the paper ground, not just as a fill.
    val today = Color(0xfff08a00)
    val onToday = Color.White
    val rule = .5.dp
}

// Neutral ground for browsing, untinted paper for the text itself.
internal val light = lightColorScheme(
    background = Color(0xfff4f5f1), surface = Color.White,
    onSurface = Color(0xff1c2320), onBackground = Color(0xff1c2320),
    // A deeper pine than a signal green: it carries text (tags, links,
    // buttons) at AA contrast on white and stays quiet as a large fill.
    primary = Color(0xff2e7d4f), onPrimary = Color.White,
    secondary = Color(0xff527a63), tertiary = Color(0xffe07b00),
    secondaryContainer = Color(0xffe9f1ed), onSecondaryContainer = Color(0xff275b41),
    primaryContainer = Color(0xffdff2e3), onPrimaryContainer = Color(0xff12593f),
    tertiaryContainer = Color(0xffffe5cd), onTertiaryContainer = Color(0xff86370f),
    surfaceVariant = Color(0xffedf0ec), onSurfaceVariant = Color(0xff5f6b66),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White,
    surfaceContainer = Color(0xfff3f5f4), surfaceContainerHigh = Color(0xffecf0ee),
    surfaceContainerHighest = Color(0xffe4e8e6), surfaceTint = Color.Transparent,
    outline = Color(0xff7e8a84), outlineVariant = Color(0xffdde3dc),
    error = Color(0xffbb3930), inverseSurface = Color(0xff272e2e),
    inverseOnSurface = Color.White, inversePrimary = Color(0xff8fe3bd)
)
internal val night = darkColorScheme(
    background = Color(0xff121614), surface = Color(0xff1c211e),
    onSurface = Color(0xffebeeef), onBackground = Color(0xffebeeef),
    primary = Color(0xff5cc47e), onPrimary = Color(0xff0c2b16),
    secondary = Color(0xffb7cec2), tertiary = Color(0xffffa578),
    secondaryContainer = Color(0xff2c4139), onSecondaryContainer = Color(0xffd6f1e0),
    primaryContainer = Color(0xff204b3c), onPrimaryContainer = Color(0xffbaf4d7),
    tertiaryContainer = Color(0xff613b28), onTertiaryContainer = Color(0xffffddc5),
    surfaceVariant = Color(0xff282f2c), onSurfaceVariant = Color(0xffa9b4ad),
    surfaceContainerLowest = Color(0xff141816), surfaceContainerLow = Color(0xff1f2421),
    surfaceContainer = Color(0xff242a26), surfaceContainerHigh = Color(0xff2a302c),
    surfaceContainerHighest = Color(0xff313832), surfaceTint = Color.Transparent,
    outline = Color(0xff8a968f), outlineVariant = Color(0xff3a433f),
    error = Color(0xffff9689), inverseSurface = Color(0xffeff4f3),
    inverseOnSurface = Color(0xff191d20), inversePrimary = Color(0xff125e45)
)

private val journalType = Typography(
    headlineLarge = TextStyle(fontSize = 32.sp, lineHeight = 40.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-.5).sp),
    headlineMedium = TextStyle(fontSize = 26.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, letterSpacing = (-.3).sp),
    headlineSmall = TextStyle(fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-.4).sp),
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 27.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.sp),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, letterSpacing = .2.sp),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 15.sp, letterSpacing = .15.sp),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium, letterSpacing = .2.sp),
    labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 26.sp, letterSpacing = .1.sp),
    bodyMedium = TextStyle(fontSize = 15.sp, lineHeight = 23.sp, letterSpacing = .1.sp),
    bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 19.sp)
)
private val journalShapes = Shapes(
    extraSmall = RoundedCornerShape(7.dp), small = RoundedCornerShape(10.dp),
    medium = JournalStyle.field, large = JournalStyle.group, extraLarge = JournalStyle.panel
)

@Composable
fun JournalTheme(config:Appearance, content:@Composable (Boolean)->Unit) {
    val dark = when(config.dark) { 1 -> false; 2 -> true; else -> isSystemInDarkTheme() }
    val density = LocalDensity.current
    val lang = when(config.language) { "en" -> Locale.ENGLISH; "zh-TW" -> Locale.TRADITIONAL_CHINESE; else -> Locale.SIMPLIFIED_CHINESE }
    CompositionLocalProvider(LocalLanguage provides lang,
        LocalDensity provides Density(density.density,density.fontScale * config.scale.coerceIn(0.8f,1.5f))) {
        MaterialTheme(colorScheme = if (dark) night else light, typography = journalType, shapes = journalShapes) {
            content(dark)
        }
    }
}
