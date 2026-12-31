package io.daytrace.app

import android.content.SharedPreferences
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import androidx.core.content.edit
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
    val photoCorner = 10.dp
    val rail = 56.dp
    val monthRow = 56.dp
    val panel = RoundedCornerShape(20.dp)
    val group = RoundedCornerShape(18.dp)
    val field = RoundedCornerShape(14.dp)
    // Deep enough to read as text on the paper ground, not just as a fill.
    val today = Color(0xffd97706)
    val onToday = Color.White
    val rule = .5.dp
}

// Neutral ground for browsing, untinted paper for the text itself.
internal val light = lightColorScheme(
    background = Color(0xfff1f4f3), surface = Color.White,
    onSurface = Color(0xff202628), onBackground = Color(0xff202628),
    // A deeper pine than a signal green: it carries text (tags, links,
    // buttons) at AA contrast on white and stays quiet as a large fill.
    primary = Color(0xff2f7d46), onPrimary = Color.White,
    secondary = Color(0xff4c7a5b), tertiary = Color(0xffe07b24),
    secondaryContainer = Color(0xffe9f1ed), onSecondaryContainer = Color(0xff275b41),
    primaryContainer = Color(0xffddf3e7), onPrimaryContainer = Color(0xff12593f),
    tertiaryContainer = Color(0xffffe5cd), onTertiaryContainer = Color(0xff86370f),
    surfaceVariant = Color(0xffe9edeb), onSurfaceVariant = Color(0xff5f6b66),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White,
    surfaceContainer = Color(0xfff3f5f4), surfaceContainerHigh = Color(0xffecf0ee),
    surfaceContainerHighest = Color(0xffe4e8e6), surfaceTint = Color.Transparent,
    outline = Color(0xff7e8a84), outlineVariant = Color(0xffdee3e0),
    error = Color(0xffbb3930), inverseSurface = Color(0xff272e2e),
    inverseOnSurface = Color.White, inversePrimary = Color(0xff8fe3bd)
)
internal val night = darkColorScheme(
    background = Color(0xff121614), surface = Color(0xff1c211e),
    onSurface = Color(0xffebeeef), onBackground = Color(0xffebeeef),
    primary = Color(0xff52be74), onPrimary = Color(0xff0c2b16),
    secondary = Color(0xffb7cec2), tertiary = Color(0xffffa578),
    secondaryContainer = Color(0xff2c4139), onSecondaryContainer = Color(0xffd6f1e0),
    primaryContainer = Color(0xff204b3c), onPrimaryContainer = Color(0xffbaf4d7),
    tertiaryContainer = Color(0xff613b28), onTertiaryContainer = Color(0xffffddc5),
    surfaceVariant = Color(0xff2b322e), onSurfaceVariant = Color(0xffa9b4ad),
    surfaceContainerLowest = Color(0xff141816), surfaceContainerLow = Color(0xff1f2421),
    surfaceContainer = Color(0xff242a26), surfaceContainerHigh = Color(0xff2a302c),
    surfaceContainerHighest = Color(0xff313832), surfaceTint = Color.Transparent,
    outline = Color(0xff8a968f), outlineVariant = Color(0xff363d39),
    error = Color(0xffff9689), inverseSurface = Color(0xffeff4f3),
    inverseOnSurface = Color(0xff191d20), inversePrimary = Color(0xff125e45)
)

private val journalType = Typography(
    headlineSmall = TextStyle(fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-.4).sp),
    titleLarge = TextStyle(fontSize = 19.sp, lineHeight = 27.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 15.sp, letterSpacing = .15.sp),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 17.sp),
    labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 26.sp),
    bodyMedium = TextStyle(fontSize = 15.sp, lineHeight = 23.sp),
    bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 19.sp)
)
private val journalShapes = Shapes(
    extraSmall = RoundedCornerShape(7.dp), small = RoundedCornerShape(10.dp),
    medium = JournalStyle.field, large = JournalStyle.group, extraLarge = JournalStyle.panel
)

data class Appearance(val dark:Int, val scale:Float, val compact:Boolean, val calendar:Boolean, val language:String) {
    constructor(p:SharedPreferences):this(p.getInt("dark",0),p.getFloat("scale",1f),p.getBoolean("compact",false),
        p.getBoolean("calendar",true),p.getString("language","zh-CN") ?: "zh-CN")
    fun write(p: SharedPreferences) = p.edit {
        putInt("dark", dark)
        putFloat("scale", scale)
        putBoolean("compact", compact)
        putBoolean("calendar", calendar)
        putString("language", language)
    }
}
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
