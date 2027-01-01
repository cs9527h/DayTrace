package io.daytrace.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

internal enum class Tool { Photo, Camera, Tag, Bullet, Undo, Redo, Expand, Collapse, Save }

@Composable
internal fun EditorTool(
    kind: Tool,
    label: String,
    enabled: Boolean = true,
    // Tools are quiet ink; the save disc is the one green action here.
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    sending: Boolean = false,
    saved: Boolean = false,
    action: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val send = kind == Tool.Save
    val active = enabled || sending
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressedScale = animateFloatAsState(
        if (pressed) .94f else 1f, tween(Motion.Press, easing = Motion.Ease), label = "tool press"
    )
    val ink by animateColorAsState(
        when {
            send && active -> colors.onPrimary
            send -> colors.onSurfaceVariant.copy(alpha = .65f)
            enabled -> tint
            else -> colors.onSurface.copy(alpha = .29f)
        }, tween(Motion.State, easing = Motion.Ease), label = "tool ink"
    )
    IconButton(
        onClick = action, enabled = enabled, interactionSource = interaction,
        modifier = Modifier.testTag("editor.${kind.name.lowercase()}").semantics { contentDescription = label }
    ) {
        val face = if (send) {
            val fill by animateColorAsState(
                if (active) colors.primary else colors.onSurface.copy(alpha = .08f),
                tween(Motion.State, easing = Motion.Ease), label = "send face"
            )
            Modifier.size(39.dp).background(fill, CircleShape).padding(9.dp)
        } else {
            Modifier.size(if (kind == Tool.Undo || kind == Tool.Redo) 20.dp else 22.dp)
        }
        // Keep a stable send target. Fast writes go straight to the checkmark;
        // an unusually slow write shows a ring in the same slot. The ring is
        // determinate on purpose: an indeterminate indicator animates forever,
        // so the composition never idles while a save is in flight (this timed
        // out ScreenTest.journalAndEditor waiting for the sheet to close).
        if (sending && !saved && !reducedMotion) {
            var slow by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                delay(400)
                slow = true
            }
            if (slow) {
                CircularProgressIndicator(
                    progress = { .75f },
                    modifier = Modifier.size(27.dp), strokeWidth = 2.dp
                )
                return@IconButton
            }
        }
        Canvas(Modifier.graphicsLayer { scaleX = pressedScale.value; scaleY = pressedScale.value }.then(face)) {
            val unit = size.width / 24f
            val stroke = (if (send) 1.9f else 1.7f) * unit
            val outline = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
            fun point(x: Int, y: Int) = Offset(x * unit, y * unit)
            fun line(x: Int, y: Int, x2: Int, y2: Int) =
                drawLine(ink, point(x, y), point(x2, y2), stroke, cap = StrokeCap.Round)
            fun Path.move(x: Int, y: Int) = moveTo(unit * x, unit * y)
            fun Path.toPoint(x: Int, y: Int) = lineTo(unit * x, unit * y)
            when (kind) {
                Tool.Photo -> {
                    drawRoundRect(ink, point(2, 3), Size(unit * 20, unit * 18), CornerRadius(unit * 4), style = outline)
                    drawCircle(ink, unit * 1.65f, point(8, 9))
                    drawPath(Path().apply {
                        move(3, 17); toPoint(8, 13); toPoint(11, 16); toPoint(17, 10); toPoint(22, 15)
                    }, ink, style = outline)
                }
                Tool.Camera -> {
                    drawPath(Path().apply {
                        move(5, 6); toPoint(7, 6); toPoint(9, 3); toPoint(15, 3); toPoint(17, 6); toPoint(19, 6)
                        quadraticTo(22*unit, 6*unit, 22*unit, 9*unit)
                        toPoint(22, 17); quadraticTo(22*unit, 20*unit, 19*unit, 20*unit)
                        toPoint(5, 20); quadraticTo(2*unit, 20*unit, 2*unit, 17*unit)
                        toPoint(2, 9); quadraticTo(2*unit, 6*unit, 5*unit, 6*unit)
                    }, ink, style = outline)
                    drawCircle(ink, unit * 4, point(12, 13), style = outline)
                    drawCircle(ink, unit, point(19, 9))
                }
                Tool.Tag -> {
                    drawPath(Path().apply {
                        move(3, 13); toPoint(13, 3); toPoint(21, 3)
                        toPoint(21, 11); toPoint(11, 21); close()
                    }, ink, style = outline)
                    drawCircle(ink, unit * 1.65f, point(16, 8))
                }
                Tool.Bullet -> {
                    for (y in 6..18 step 6) {
                        drawCircle(ink, unit * 1.3f, point(4, y))
                        line(9, y, if (y == 18) 17 else 21, y)
                    }
                }
                Tool.Undo, Tool.Redo -> scale(scaleX = if (kind == Tool.Undo) 1f else -1f, scaleY = 1f) {
                    line(4, 9, 9, 4)
                    line(4, 9, 9, 14)
                    line(4, 9, 15, 9)
                    drawArc(ink, -90f, 180f, false, point(10, 9), Size(unit * 10, unit * 10), style = outline)
                    line(15, 19, 9, 19)
                }
                Tool.Expand -> {
                    line(13, 4, 20, 4); line(20, 4, 20, 11)
                    line(11, 20, 4, 20); line(4, 20, 4, 13)
                    line(4, 20, 10, 14); line(20, 4, 14, 10)
                }
                Tool.Collapse -> {
                    line(20, 10, 14, 10); line(14, 10, 14, 4)
                    line(10, 14, 10, 20); line(10, 14, 4, 14)
                    line(4, 20, 10, 14); line(20, 4, 14, 10)
                }
                Tool.Save -> {
                    if (saved) {
                        line(4, 12, 10, 18); line(10, 18, 21, 6)
                    } else {
                        drawPath(Path().apply {
                            move(2, 11); toPoint(21, 3); toPoint(15, 22); toPoint(10, 14); close()
                        }, ink, style = outline)
                        line(10, 14, 21, 3)
                    }
                }
            }
        }
    }
}
