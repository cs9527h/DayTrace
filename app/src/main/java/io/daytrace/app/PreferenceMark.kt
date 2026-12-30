package io.daytrace.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.dp

internal enum class PreferenceMark {
    Theme, Type, Globe, Calendar, Photo, Tag, Lock, Timer, Fingerprint, Screen,
    Recent, Archive, Restore, Export, Verify, Schedule, Release, License, Next
}

@Composable
internal fun PreferenceBadge(mark: PreferenceMark) {
    val dark = MaterialTheme.colorScheme.background.luminance() < .35f
    val ink = when (mark) {
        PreferenceMark.Theme, PreferenceMark.Type, PreferenceMark.Globe ->
            if (dark) Color(0xffcdb6ff) else Color(0xff7656bd)
        PreferenceMark.Screen, PreferenceMark.Lock, PreferenceMark.Timer,
        PreferenceMark.Recent, PreferenceMark.Fingerprint ->
            if (dark) Color(0xffffc787) else Color(0xffb46326)
        PreferenceMark.Archive, PreferenceMark.Export, PreferenceMark.Restore,
        PreferenceMark.Schedule, PreferenceMark.Verify ->
            if (dark) Color(0xff90c9ff) else Color(0xff3074b6)
        else -> MaterialTheme.colorScheme.primary
    }
    Box(Modifier.size(29.dp).background(ink.copy(alpha = if (dark) .16f else .105f),
        RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
        PreferenceIcon(mark, Modifier.size(19.dp), ink)
    }
}

/** Original marks on a 24-unit grid. Decorative only; the row supplies the accessible label. */
@Composable
internal fun PreferenceIcon(mark: PreferenceMark, modifier: Modifier = Modifier, tint: Color? = null) {
    val colors = MaterialTheme.colorScheme
    val ink = tint ?: if (mark == PreferenceMark.Next) colors.outline.copy(alpha=.75f) else colors.primary
    val accent = ink
    Canvas(modifier.size(22.dp)) {
        val line = Stroke(1.65f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun point(x: Int, y: Int) = Offset(x.toFloat(), y.toFloat())
        fun path(block: Path.() -> Unit) = drawPath(Path().apply(block), ink, style = line)
        fun stroke(x: Int, y: Int, u: Int, v: Int) =
            drawLine(ink, point(x, y), point(u, v), line.width, StrokeCap.Round)
        fun frame(x: Int, y: Int, w: Int, h: Int) = drawRoundRect(
            ink, point(x, y), Size(w.toFloat(), h.toFloat()), CornerRadius(2.5f), style = line
        )
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            when (mark) {
                PreferenceMark.Theme -> {
                    path {
                        moveTo(11f, 3f)
                        cubicTo(8f, 9f, 15f, 16f, 21f, 13f)
                        cubicTo(19f, 25f, 3f, 23f, 3f, 12f)
                        cubicTo(3f, 7f, 7f, 3.5f, 11f, 3f)
                        close()
                    }
                    drawCircle(accent, 2.1f, point(17, 6))
                }
                PreferenceMark.Type -> {
                    stroke(3, 18, 9, 5)
                    stroke(9, 5, 15, 18)
                    stroke(6, 13, 12, 13)
                    stroke(15, 10, 22, 10)
                    stroke(19, 10, 19, 18)
                }
                PreferenceMark.Globe -> {
                    drawCircle(ink, 9f, point(12, 12), style = line)
                    drawOval(ink, Offset(8.5f, 3f), Size(7f, 18f), style = line)
                    stroke(3, 12, 21, 12)
                }
                PreferenceMark.Calendar, PreferenceMark.Schedule -> {
                    frame(3, 5, 18, 16)
                    stroke(8, 3, 8, 7)
                    stroke(16, 3, 16, 7)
                    stroke(3, 10, 21, 10)
                    if (mark == PreferenceMark.Calendar) drawCircle(accent, 1.75f, point(8, 15))
                    else {
                        stroke(9, 15, 11, 17)
                        stroke(11, 17, 15, 13)
                    }
                }
                PreferenceMark.Photo -> {
                    frame(3, 4, 18, 16)
                    drawCircle(accent, 1.75f, point(9, 9))
                    path {
                        moveTo(3f, 17f)
                        lineTo(8f, 13f)
                        lineTo(11f, 15f)
                        lineTo(16f, 10f)
                        lineTo(21f, 15f)
                    }
                }
                PreferenceMark.Tag -> {
                    path {
                        moveTo(4f, 5f)
                        quadraticTo(4f, 3f, 6f, 3f)
                        lineTo(12f, 3f)
                        lineTo(21f, 12f)
                        quadraticTo(22f, 13f, 21f, 14f)
                        lineTo(14f, 21f)
                        quadraticTo(13f, 22f, 12f, 21f)
                        lineTo(4f, 13f)
                        close()
                    }
                    drawCircle(accent, 1.65f, point(9, 8))
                }
                PreferenceMark.Lock -> {
                    frame(5, 10, 14, 11)
                    path {
                        moveTo(8f, 10f)
                        lineTo(8f, 7f)
                        cubicTo(8f, 1f, 16f, 1f, 16f, 7f)
                        lineTo(16f, 10f)
                    }
                    stroke(12, 14, 12, 17)
                }
                PreferenceMark.Timer -> {
                    drawCircle(ink, 8f, point(12, 13), style = line)
                    stroke(12, 9, 12, 13)
                    stroke(12, 13, 15, 15)
                    stroke(10, 2, 14, 2)
                }
                PreferenceMark.Fingerprint -> path {
                    moveTo(3f, 15f)
                    cubicTo(3f, -1f, 21f, -1f, 21f, 12f)
                    moveTo(5f, 19f)
                    cubicTo(7f, 17f, 5f, 7f, 12f, 7f)
                    cubicTo(20f, 7f, 15f, 16f, 20f, 18f)
                    moveTo(9f, 21f)
                    cubicTo(11f, 18f, 8f, 11f, 12f, 11f)
                    cubicTo(15f, 11f, 12f, 17f, 16f, 21f)
                }
                PreferenceMark.Screen -> {
                    frame(6, 2, 12, 20)
                    stroke(3, 21, 21, 3)
                }
                PreferenceMark.Recent -> {
                    frame(3, 7, 14, 14)
                    path {
                        moveTo(8f, 3f)
                        lineTo(18f, 3f)
                        quadraticTo(21f, 3f, 21f, 6f)
                        lineTo(21f, 16f)
                    }
                    stroke(7, 14, 13, 14)
                }
                PreferenceMark.Archive -> {
                    frame(3, 4, 18, 5)
                    path {
                        moveTo(5f, 9f)
                        lineTo(5f, 18f)
                        quadraticTo(5f, 20f, 7f, 20f)
                        lineTo(17f, 20f)
                        quadraticTo(19f, 20f, 19f, 18f)
                        lineTo(19f, 9f)
                    }
                    stroke(10, 13, 14, 13)
                }
                PreferenceMark.Restore -> {
                    drawArc(ink, -155f, 300f, false, point(4, 4), Size(16f, 16f), style = line)
                    stroke(4, 4, 4, 10)
                    stroke(4, 10, 9, 10)
                    stroke(12, 9, 12, 13)
                    stroke(12, 13, 15, 14)
                }
                PreferenceMark.Export -> {
                    path {
                        moveTo(4f, 12f)
                        lineTo(4f, 18f)
                        quadraticTo(4f, 21f, 7f, 21f)
                        lineTo(17f, 21f)
                        quadraticTo(20f, 21f, 20f, 18f)
                        lineTo(20f, 12f)
                    }
                    stroke(12, 3, 12, 15)
                    stroke(7, 8, 12, 3)
                    stroke(12, 3, 17, 8)
                }
                PreferenceMark.Verify -> {
                    drawCircle(ink, 9f, point(12, 12), style = line)
                    stroke(8, 12, 11, 15)
                    stroke(11, 15, 16, 9)
                }
                PreferenceMark.Release -> {
                    drawCircle(ink, 9f, point(12, 12), style = line)
                    stroke(12, 7, 12, 16)
                    stroke(8, 11, 12, 7)
                    stroke(12, 7, 16, 11)
                }
                PreferenceMark.License -> {
                    frame(5, 3, 14, 18)
                    stroke(9, 8, 15, 8)
                    stroke(9, 12, 15, 12)
                    stroke(9, 16, 12, 16)
                }
                PreferenceMark.Next -> {
                    stroke(9, 5, 16, 12)
                    stroke(16, 12, 9, 19)
                }
            }
        }
    }
}
