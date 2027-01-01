package io.daytrace.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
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
    Recent, Archive, Restore, Export, Verify, Schedule, Release, License, Next, Sync, Import
}

@Composable
internal fun PreferenceBadge(mark: PreferenceMark) {
    // Soft tinted badges, one quiet hue per mark, like a well-kept
    // settings list: colour helps scanning without shouting.
    val ink = when (mark) {
        PreferenceMark.Theme -> Color(0xff6a6fc0)
        PreferenceMark.Type -> Color(0xff4a7fb5)
        PreferenceMark.Globe -> Color(0xff2f8f83)
        PreferenceMark.Calendar -> Color(0xff3d8b57)
        PreferenceMark.Photo -> Color(0xffd98a2b)
        PreferenceMark.Tag -> Color(0xffc05a7a)
        PreferenceMark.Lock -> Color(0xffb57f2a)
        PreferenceMark.Timer -> Color(0xff7a68b8)
        PreferenceMark.Fingerprint -> Color(0xff2f8f83)
        PreferenceMark.Screen -> Color(0xff5d6d7e)
        PreferenceMark.Recent -> Color(0xff4a7fb5)
        PreferenceMark.Archive -> Color(0xffa06a3a)
        PreferenceMark.Restore -> Color(0xff3d8b57)
        PreferenceMark.Import -> Color(0xff2f8f83)
        PreferenceMark.Export -> Color(0xff4a7fb5)
        PreferenceMark.Verify -> Color(0xff3d8b57)
        PreferenceMark.Schedule -> Color(0xffd98a2b)
        PreferenceMark.Sync -> Color(0xff3a8fb7)
        PreferenceMark.Release -> Color(0xff7a68b8)
        PreferenceMark.License -> Color(0xff5d6d7e)
        PreferenceMark.Next -> MaterialTheme.colorScheme.outline
    }
    Box(Modifier.size(32.dp).background(ink.copy(alpha = .13f),
        RoundedCornerShape(11.dp)), contentAlignment = Alignment.Center) {
        PreferenceIcon(mark, Modifier.size(20.dp), ink)
    }
}

/** Original marks on a 24-unit grid. Decorative only; the row supplies the accessible label. */
@Composable
internal fun PreferenceIcon(mark: PreferenceMark, modifier: Modifier = Modifier, tint: Color? = null) {
    val colors = MaterialTheme.colorScheme
    val ink = tint ?: if (mark == PreferenceMark.Next) colors.outline.copy(alpha=.75f) else colors.secondary
    val accent = ink
    Canvas(modifier.size(22.dp)) {
        val line = Stroke(1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun point(x: Int, y: Int) = Offset(x.toFloat(), y.toFloat())
        fun path(block: Path.() -> Unit) = drawPath(Path().apply(block), ink, style = line)
        fun stroke(x: Int, y: Int, u: Int, v: Int) =
            drawLine(ink, point(x, y), point(u, v), line.width, StrokeCap.Round)
        fun frame(x: Int, y: Int, w: Int, h: Int) = drawRoundRect(
            ink, point(x, y), Size(w.toFloat(), h.toFloat()), CornerRadius(3f), style = line
        )
        // Same optical grid as Ink: 1.7 stroke, round caps/joins, content
        // inside 3.5..20.5 with round shapes a touch wider.
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            when (mark) {
                PreferenceMark.Theme -> {
                    // Crescent moon with a small sun dot, both in bounds.
                    path {
                        moveTo(19f, 14.5f)
                        cubicTo(16.5f, 17.5f, 12.5f, 19f, 9.5f, 17.5f)
                        cubicTo(5f, 15.3f, 3.8f, 9.5f, 6.5f, 5.8f)
                        cubicTo(7.8f, 4f, 9.8f, 3.2f, 11.5f, 3.5f)
                        cubicTo(9f, 6.5f, 9f, 10.5f, 11.5f, 13f)
                        cubicTo(13.8f, 15.3f, 16.8f, 15.8f, 19f, 14.5f)
                        close()
                    }
                    drawCircle(accent, 1.7f, Offset(18f, 6f))
                }
                PreferenceMark.Type -> {
                    path {
                        moveTo(3.5f, 18.5f); lineTo(8f, 6f); lineTo(12.5f, 18.5f)
                        moveTo(5.4f, 14f); lineTo(10.6f, 14f)
                    }
                    path {
                        moveTo(15f, 10.5f); lineTo(20.5f, 10.5f)
                        moveTo(17.8f, 10.5f); lineTo(17.8f, 18.5f)
                    }
                }
                PreferenceMark.Globe -> {
                    drawCircle(ink, 8.5f, point(12, 12), style = line)
                    drawOval(ink, Offset(8.8f, 3.5f), Size(6.4f, 17f), style = line)
                    path { moveTo(3.5f, 12f); lineTo(20.5f, 12f) }
                }
                PreferenceMark.Calendar, PreferenceMark.Schedule -> {
                    frame(4, 5, 16, 16)
                    stroke(8, 3, 8, 7)
                    stroke(16, 3, 16, 7)
                    path { moveTo(4f, 10f); lineTo(20f, 10f) }
                    if (mark == PreferenceMark.Calendar) drawCircle(accent, 1.6f, Offset(8.5f, 15.5f))
                    else path {
                        moveTo(9f, 15f); lineTo(11.2f, 17.2f); lineTo(15.5f, 13.2f)
                    }
                }
                PreferenceMark.Photo -> {
                    frame(4, 5, 16, 14)
                    drawCircle(accent, 1.5f, Offset(8.5f, 9.5f))
                    path {
                        moveTo(4.5f, 16.8f); lineTo(8.5f, 12.8f); lineTo(11.3f, 15.3f)
                        lineTo(16f, 10.8f); lineTo(19.5f, 14.3f)
                    }
                }
                PreferenceMark.Tag -> {
                    path {
                        moveTo(3.5f, 5f); quadraticTo(3.5f, 3.5f, 5f, 3.5f); lineTo(12f, 3.5f)
                        lineTo(20.3f, 11.8f); quadraticTo(21f, 12.5f, 20.3f, 13.2f)
                        lineTo(13.2f, 20.3f); quadraticTo(12.5f, 21f, 11.8f, 20.3f)
                        lineTo(3.5f, 12f); close()
                    }
                    drawCircle(accent, 1.35f, Offset(8.3f, 8.3f), style = line)
                }
                PreferenceMark.Lock -> {
                    frame(5, 10, 14, 10)
                    path {
                        moveTo(8.5f, 10f); lineTo(8.5f, 7.5f)
                        cubicTo(8.5f, 3.8f, 15.5f, 3.8f, 15.5f, 7.5f)
                        lineTo(15.5f, 10f)
                    }
                    drawCircle(accent, 1.5f, Offset(12f, 14.5f))
                }
                PreferenceMark.Timer -> {
                    drawCircle(ink, 7.5f, Offset(12f, 13.5f), style = line)
                    path {
                        moveTo(12f, 9.5f); lineTo(12f, 13.5f); lineTo(15f, 15.5f)
                        moveTo(9.5f, 3.5f); lineTo(14.5f, 3.5f)
                    }
                }
                PreferenceMark.Fingerprint -> path {
                    moveTo(4f, 14f)
                    cubicTo(4f, 7f, 7.5f, 3.5f, 12f, 3.5f)
                    cubicTo(16.5f, 3.5f, 20f, 7f, 20f, 12f)
                    moveTo(6f, 18.5f)
                    cubicTo(7f, 15f, 6.5f, 9f, 10f, 7.5f)
                    cubicTo(14f, 6f, 17.5f, 9.5f, 16.5f, 14f)
                    cubicTo(16f, 16.5f, 17f, 18.5f, 18.5f, 20f)
                    moveTo(9.5f, 20.5f)
                    cubicTo(10.5f, 17f, 9.5f, 12f, 12.5f, 11f)
                    cubicTo(15f, 10.2f, 13.5f, 15f, 14.5f, 18f)
                }
                PreferenceMark.Screen -> {
                    frame(7, 4, 10, 16)
                    path { moveTo(4f, 20f); lineTo(20f, 4f) }
                }
                PreferenceMark.Recent -> {
                    frame(4, 8, 13, 13)
                    path {
                        moveTo(8f, 4f); lineTo(17.5f, 4f)
                        quadraticTo(20f, 4f, 20f, 6.5f); lineTo(20f, 16f)
                    }
                    path { moveTo(7.5f, 14.5f); lineTo(13.5f, 14.5f) }
                }
                PreferenceMark.Archive -> {
                    frame(4, 4, 16, 5)
                    path {
                        moveTo(5.5f, 9f); lineTo(5.5f, 18f)
                        quadraticTo(5.5f, 20.5f, 8f, 20.5f); lineTo(16f, 20.5f)
                        quadraticTo(18.5f, 20.5f, 18.5f, 18f); lineTo(18.5f, 9f)
                    }
                    path { moveTo(10f, 14f); lineTo(14f, 14f) }
                }
                PreferenceMark.Restore -> {
                    // Import: arrow down into the tray, mirroring Export.
                    path {
                        moveTo(12f, 3.5f); lineTo(12f, 14.5f)
                        moveTo(7.5f, 10f); lineTo(12f, 14.5f); lineTo(16.5f, 10f)
                    }
                    path {
                        moveTo(4.5f, 15f); lineTo(4.5f, 17.5f)
                        quadraticTo(4.5f, 20.5f, 7.5f, 20.5f); lineTo(16.5f, 20.5f)
                        quadraticTo(19.5f, 20.5f, 19.5f, 17.5f); lineTo(19.5f, 15f)
                    }
                }
                PreferenceMark.Export -> {
                    path {
                        moveTo(12f, 14.5f); lineTo(12f, 3.5f)
                        moveTo(7.5f, 8f); lineTo(12f, 3.5f); lineTo(16.5f, 8f)
                    }
                    path {
                        moveTo(4.5f, 15f); lineTo(4.5f, 17.5f)
                        quadraticTo(4.5f, 20.5f, 7.5f, 20.5f); lineTo(16.5f, 20.5f)
                        quadraticTo(19.5f, 20.5f, 19.5f, 17.5f); lineTo(19.5f, 15f)
                    }
                }
                PreferenceMark.Verify -> {
                    drawCircle(ink, 8.5f, point(12, 12), style = line)
                    path { moveTo(8f, 12.3f); lineTo(11f, 15.3f); lineTo(16.3f, 8.8f) }
                }
                PreferenceMark.Release -> {
                    drawCircle(ink, 8.5f, point(12, 12), style = line)
                    path {
                        moveTo(12f, 16.5f); lineTo(12f, 7.5f)
                        moveTo(8.2f, 11.2f); lineTo(12f, 7.5f); lineTo(15.8f, 11.2f)
                    }
                }
                PreferenceMark.License -> {
                    frame(6, 4, 12, 16)
                    path {
                        moveTo(9f, 8.5f); lineTo(15f, 8.5f)
                        moveTo(9f, 12f); lineTo(15f, 12f)
                        moveTo(9f, 15.5f); lineTo(12.5f, 15.5f)
                    }
                }
                PreferenceMark.Sync -> {
                    // Cloud with an up-down pair, kept inside the grid.
                    path {
                        moveTo(7f, 17.5f)
                        cubicTo(4.2f, 17.5f, 3f, 15.2f, 4.2f, 13f)
                        cubicTo(5f, 11.4f, 6.6f, 10.8f, 8f, 11.2f)
                        cubicTo(8.8f, 8.2f, 11.4f, 6.3f, 14.2f, 6.8f)
                        cubicTo(16.8f, 7.3f, 18.4f, 9.4f, 18.2f, 11.8f)
                        cubicTo(19.8f, 12.6f, 20.6f, 14.2f, 20.2f, 15.8f)
                        cubicTo(19.8f, 17.2f, 18.6f, 17.5f, 17.4f, 17.5f)
                        close()
                    }
                }
                PreferenceMark.Import -> {
                    // Book with a down arrow: another journal coming in.
                    path {
                        moveTo(5f, 4f); lineTo(15f, 4f)
                        quadraticTo(19f, 4f, 19f, 8f); lineTo(19f, 20f)
                        lineTo(8f, 20f); quadraticTo(5f, 20f, 5f, 17f); close()
                        moveTo(5f, 17f); quadraticTo(5f, 14f, 8f, 14f); lineTo(19f, 14f)
                    }
                    path {
                        moveTo(12f, 7f); lineTo(12f, 11.5f)
                        moveTo(9.8f, 9.6f); lineTo(12f, 11.5f); lineTo(14.2f, 9.6f)
                    }
                }
                PreferenceMark.Next -> path {
                    moveTo(9.5f, 5.5f); lineTo(15.5f, 12f); lineTo(9.5f, 18.5f)
                }
            }
        }
    }
}
