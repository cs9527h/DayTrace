package io.daytrace.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal enum class Tool { Photo, Camera, Tag, Bullet, Undo, Redo, Expand, Collapse, Save }

@Composable
internal fun EditorTool(
    kind: Tool,
    label: String,
    enabled: Boolean = true,
    tint: Color = MaterialTheme.colorScheme.primary,
    action: () -> Unit
) {
    IconButton(
        onClick = action, enabled = enabled, colors = IconButtonDefaults.iconButtonColors(
            contentColor = tint, disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .25f)
        ),
        modifier = Modifier.testTag("editor.${kind.name.lowercase()}").semantics { contentDescription = label }
    ) {
        val ink = LocalContentColor.current
        Canvas(Modifier.size(if (kind == Tool.Save) 26.dp else 22.dp)) {
            val unit = size.width / 24
            val stroke = 1.7f * unit
            val outline = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
            fun point(x: Int, y: Int) = Offset(x * unit, y * unit)
            fun line(x: Int, y: Int, x2: Int, y2: Int) =
                drawLine(ink, point(x, y), point(x2, y2), stroke, cap = StrokeCap.Round)
            when (kind) {
                Tool.Photo -> {
                    drawRoundRect(ink, point(3, 3), Size(unit * 18, unit * 18), CornerRadius(unit * 4), style = outline)
                    drawCircle(ink, unit * 1.7f, point(9, 9))
                    line(3, 18, 9, 13)
                    line(9, 13, 12, 16)
                    line(12, 16, 17, 11)
                    line(17, 11, 21, 15)
                }
                Tool.Camera -> {
                    drawRoundRect(ink, point(2, 6), Size(unit * 20, unit * 14), CornerRadius(unit * 3), style = outline)
                    drawCircle(ink, unit * 4, point(12, 13), style = outline)
                    line(9, 3, 15, 3)
                }
                Tool.Tag -> {
                    drawPath(Path().apply {
                        moveTo(unit * 3, unit * 13)
                        lineTo(unit * 13, unit * 3)
                        lineTo(unit * 21, unit * 3)
                        lineTo(unit * 21, unit * 11)
                        lineTo(unit * 11, unit * 21)
                        close()
                    }, ink, style = outline)
                    drawCircle(ink, unit * 1.5f, point(16, 8), style = outline)
                }
                Tool.Bullet -> {
                    for (y in listOf(5, 12, 19)) {
                        drawCircle(ink, unit * 1.5f, point(4, y))
                        line(9, y, 21, y)
                    }
                }
                Tool.Undo, Tool.Redo -> scale(scaleX = if (kind == Tool.Undo) 1f else -1f, scaleY = 1f) {
                    line(4, 9, 8, 5)
                    line(4, 9, 8, 13)
                    line(4, 9, 15, 9)
                    drawArc(ink, -90f, 180f, false, point(10, 9), Size(unit * 10, unit * 10), style = outline)
                    line(15, 19, 9, 19)
                }
                Tool.Expand -> {
                    line(14, 4, 20, 4)
                    line(20, 4, 20, 10)
                    line(10, 20, 4, 20)
                    line(4, 20, 4, 14)
                    line(4, 20, 9, 15)
                    line(20, 4, 15, 9)
                }
                Tool.Collapse -> {
                    line(20, 9, 15, 9)
                    line(15, 9, 15, 4)
                    line(9, 15, 9, 20)
                    line(9, 15, 4, 15)
                    line(4, 20, 9, 15)
                    line(20, 4, 15, 9)
                }
                Tool.Save -> drawPath(Path().apply {
                    moveTo(unit * 2, unit * 11)
                    lineTo(unit * 22, unit * 2)
                    lineTo(unit * 17, unit * 22)
                    lineTo(unit * 11, unit * 16)
                    lineTo(unit * 19, unit * 6)
                    lineTo(unit * 9, unit * 14)
                    close()
                }, ink)
            }
        }
    }
}
