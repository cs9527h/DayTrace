package io.daytrace.app

import android.content.SharedPreferences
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

/** Shared optical sizes. Tap targets stay larger than the visible controls. */
internal object JournalStyle {
    val pageInset = 18.dp
    val photoGap = 4.dp
    val photoCorner = 9.dp
    val rail = 68.dp
    val today = Color(0xffba5132)
    val onToday = Color(0xffffffff)
}

private val light = lightColorScheme(
    background = Color(0xfff6f3ec), surface = Color(0xfffffcf7),
    onSurface = Color(0xff273331), onBackground = Color(0xff273331),
    primary = Color(0xff205c56), onPrimary = Color.White,
    secondary = Color(0xff526862), tertiary = Color(0xffa64b31),
    secondaryContainer = Color(0xffe6ebe4), onSecondaryContainer = Color(0xff174d42),
    primaryContainer = Color(0xffd9eae2), onPrimaryContainer = Color(0xff154239),
    tertiaryContainer = Color(0xffffdfbc), onTertiaryContainer = Color(0xff71370e),
    surfaceVariant = Color(0xffebe8df), onSurfaceVariant = Color(0xff626961),
    surfaceContainer = Color(0xfff3efe6), surfaceContainerHigh = Color(0xffeeeae0),
    surfaceContainerHighest = Color(0xffe9e4d9), surfaceContainerLow = Color(0xfff9f6ef),
    outline = Color(0xff717d77), outlineVariant = Color(0xffddd9cf)
)
private val night = darkColorScheme(
    background = Color(0xff171e1d), surface = Color(0xff171e1d),
    onSurface = Color(0xffe5e9e2), onBackground = Color(0xffe5e9e2),
    primary = Color(0xff9cd6c3), onPrimary = Color(0xff0b392f),
    secondary = Color(0xffbdd4ca), tertiary = Color(0xffffbd84),
    secondaryContainer = Color(0xff31463d), onSecondaryContainer = Color(0xffcdf1df),
    primaryContainer = Color(0xff285146), onPrimaryContainer = Color(0xffcbf2e4),
    tertiaryContainer = Color(0xff644022), onTertiaryContainer = Color(0xffffdfbc),
    surfaceVariant = Color(0xff29332f), onSurfaceVariant = Color(0xffb7c4bd),
    surfaceContainer = Color(0xff202928), surfaceContainerHigh = Color(0xff29312e),
    surfaceContainerHighest = Color(0xff303936), surfaceContainerLow = Color(0xff1b2420),
    outline = Color(0xff8c9c95), outlineVariant = Color(0xff38433f)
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
        MaterialTheme(colorScheme = if (dark) night else light, typography = Typography(
            headlineSmall = TextStyle(fontSize = 22.sp, lineHeight = 29.sp, letterSpacing = (-.4).sp),
            titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 27.sp),
            titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 23.sp),
            labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 15.sp, letterSpacing = .25.sp),
            labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 17.sp),
            labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 19.sp),
            bodyLarge = TextStyle(fontSize=16.sp, lineHeight=26.sp),
            bodyMedium = TextStyle(fontSize=15.sp, lineHeight=24.sp),
            bodySmall = TextStyle(fontSize=13.sp, lineHeight=20.sp)
        )) { content(dark) }
    }
}
