package io.daytrace.app

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/** Shared drawing grid. Stroke endpoints and optical insets match the editor tools. */
internal enum class Glyph {
    Back, Close, Edit, Search, Arrow, Check, More, Archive, Bin, Heart, History,
    Settings, Restore, Tags, Expand, Save, Calendar, Adjust, Pen, Photo, Copy
}

@Composable
internal fun Ink(
    mark: Glyph, label: String? = null, modifier: Modifier = Modifier,
    color: Color = LocalContentColor.current, filled: Boolean = false
) {
    Canvas(modifier.size(22.dp).then(if (label == null) Modifier else Modifier.semantics {
        contentDescription = label
    })) {
        val pen = Stroke(width = 1.75f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun line(x: Int, y: Int, a: Int, b: Int) =
            drawLine(color, Offset(x.toFloat(), y.toFloat()), Offset(a.toFloat(), b.toFloat()), pen.width, StrokeCap.Round)
        fun circle(x: Int, y: Int, r: Float) = drawCircle(color, r, Offset(x.toFloat(), y.toFloat()), style = pen)
        fun box(x: Float, y: Float, w: Float, h: Float, r: Float = 3f) =
            drawRoundRect(color, Offset(x, y), Size(w,h), CornerRadius(r), style = pen)
        fun curve(fill: Boolean = false, draw: Path.() -> Unit) =
            drawPath(Path().apply(draw), color, style = if (fill) Fill else pen)
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            when (mark) {
                Glyph.Back -> curve { moveTo(14.8f, 4.6f); lineTo(7.4f, 12f); lineTo(14.8f, 19.4f) }
                Glyph.Close -> { line(5, 5, 19, 19); line(5, 19, 19, 5) }
                Glyph.Arrow -> { line(6, 10, 12, 16); line(12, 16, 18, 10) }
                Glyph.Check -> { line(3, 13, 9, 19); line(9, 19, 21, 5) }
                Glyph.More -> repeat(3) { drawCircle(color, 1.85f, Offset(4.2f + 7.8f * it, 12f)) }
                Glyph.Search -> { circle(10, 10, 7.6f); line(16, 16, 22, 22) }
                Glyph.Calendar -> {
                    box(2.5f,4.5f,19f,17f,4f)
                    line(7,2,7,7); line(17,2,17,7); line(3,10,21,10)
                    repeat(3) { drawCircle(color, 1.2f, Offset(7f + it * 5, 15.7f)) }
                }
                Glyph.Bin -> {
                    line(2,6,22,6); line(9,3,15,3); line(10,10,10,17); line(14,10,14,17)
                    curve { moveTo(5f,6f); lineTo(6f,19f); quad(6f,21.5f,9f,21.5f)
                        lineTo(15f,21.5f); quad(18f,21.5f,18f,19f); lineTo(19f,6f) }
                }
                Glyph.Pen, Glyph.Edit -> {
                    if (mark == Glyph.Edit) curve {
                        moveTo(11f,4f); lineTo(7f,4f); quad(3f,4f,3f,8f)
                        lineTo(3f,17f); quad(3f,21f,7f,21f)
                        lineTo(16f,21f); quad(20f,21f,20f,17f); lineTo(20f,13f)
                    }
                    curve {
                        val u = if (mark == Glyph.Pen) 4f else 0f
                        moveTo(9f-u,15f+u); lineTo(10f-u,11f+u); lineTo(18f,3f)
                        quad(19.5f,1.5f,21f,3f); quad(22.5f,4.5f,21f,6f)
                        lineTo(13f-u,14f+u); close()
                    }
                    line(16,5,19,8)
                }
                Glyph.Heart -> curve(filled) {
                    moveTo(12f,21f); cubicTo(10f,19.4f,2f,14f,2f,9f)
                    cubicTo(2f,3.2f,8.5f,1.2f,12f,6.3f)
                    cubicTo(15.5f,1.2f,22f,3.2f,22f,9f)
                    cubicTo(22f,14f,14f,19.4f,12f,21f); close()
                }
                Glyph.History, Glyph.Restore -> {
                    drawArc(color, 209f, 300f, false, Offset(2.5f,2.5f), Size(19f,19f), style = pen)
                    line(3,3,3,8); line(3,8,8,8)
                    if (mark == Glyph.History) { line(12,7,12,12); line(12,12,16,14) }
                    else { line(12,9,12,16); line(9,12,12,9); line(15,12,12,9) }
                }
                Glyph.Settings -> {
                    // A scalloped six-lobed dial with a clear centre at 18dp.
                    curve {
                        moveTo(10f,2f); lineTo(14f,2f); lineTo(15f,4.6f); lineTo(17f,5.7f)
                        lineTo(19.6f,5.3f); lineTo(21.7f,8.8f); lineTo(20f,11f)
                        lineTo(20f,13f); lineTo(21.7f,15.2f); lineTo(19.6f,18.7f)
                        lineTo(17f,18.3f); lineTo(15f,19.4f); lineTo(14f,22f)
                        lineTo(10f,22f); lineTo(9f,19.4f); lineTo(7f,18.3f); lineTo(4.4f,18.7f)
                        lineTo(2.3f,15.2f); lineTo(4f,13f); lineTo(4f,11f); lineTo(2.3f,8.8f)
                        lineTo(4.4f,5.3f); lineTo(7f,5.7f); lineTo(9f,4.6f); close()
                    }
                    circle(12,12,3.4f)
                }
                Glyph.Tags -> {
                    curve {
                        moveTo(3f,4f); quad(3f,3f,4f,3f); lineTo(12f,3f); lineTo(21f,12f)
                        quad(22f,13f,21f,14f); lineTo(14f,21f); quad(13f,22f,12f,21f)
                        lineTo(3f,12f); close()
                    }
                    circle(8,8,1.45f)
                }
                Glyph.Expand -> { line(4,10,4,4); line(4,4,10,4); line(20,14,20,20); line(20,20,14,20) }
                Glyph.Archive -> { box(2f,3f,20f,5f,1.6f); box(4f,8f,16f,13f,2f); line(10,13,14,13) }
                Glyph.Save -> {
                    line(12,2,12,15); line(7,10,12,15); line(12,15,17,10)
                    curve { moveTo(3f,15f); lineTo(3f,17f); quad(3f,21f,7f,21f)
                        lineTo(17f,21f); quad(21f,21f,21f,17f); lineTo(21f,15f) }
                }
                Glyph.Adjust -> {
                    line(2,7,6,7); circle(9,7,2.8f); line(12,7,22,7)
                    line(2,17,12,17); circle(15,17,2.8f); line(18,17,22,17)
                }
                Glyph.Photo -> {
                    box(2f,3f,20f,18f,4f); drawCircle(color,1.6f,Offset(8f,9f))
                    curve { moveTo(3f,17f); lineTo(8f,13f); lineTo(11f,16f); lineTo(17f,10f); lineTo(22f,15f) }
                }
                Glyph.Copy -> { box(3f,7f,14f,14f); line(8,3,21,3); line(21,3,21,16) }
            }
        }
    }
}

private fun Path.quad(x: Float, y: Float, ex: Float, ey: Float) = quadraticTo(x,y,ex,ey)

@Composable
internal fun RoundAction(
    action: () -> Unit, lifted: Boolean = true,
    icon: @Composable () -> Unit
) {
    val presses = remember { MutableInteractionSource() }
    val down by presses.collectIsPressedAsState()
    val amount = animateFloatAsState(if (down) .90f else 1f, tween(Motion.Press), label = "press")
    val colors = MaterialTheme.colorScheme
    // A clipped ripple keeps press feedback visible even when the user has
    // removed animations and the scale below snaps instead of easing.
    Box(Modifier.size(48.dp).clip(CircleShape).clickable(
        interactionSource = presses, indication = ripple(), role = Role.Button, onClick = action
    ), contentAlignment = Alignment.Center) {
        val face = if (!lifted) Modifier else Modifier
            .shadow(2.dp, CircleShape, ambientColor = Color.Black.copy(alpha = .08f), spotColor = Color.Black.copy(alpha = .12f))
            .background(colors.surface, CircleShape)
        Box(Modifier.size(38.dp).graphicsLayer {
            scaleX = amount.value
            scaleY = scaleX
        }.then(face), contentAlignment = Alignment.Center) { icon() }
    }
}

@Composable
internal fun PaperMenu(expanded: Boolean, onDismissRequest: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    DropdownMenu(
        expanded, onDismissRequest, shape = JournalStyle.group, containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp, shadowElevation = 7.dp, content = content
    )
}

@Composable
internal fun MenuOption(
    text: String, mark: Glyph?, danger: Boolean = false,
    modifier: Modifier = Modifier, click: () -> Unit
) {
    val color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    DropdownMenuItem(
        text = { Text(text, style = MaterialTheme.typography.bodyMedium, color = color) },
        leadingIcon = mark?.let { glyph ->
            { Ink(glyph, modifier = Modifier.size(19.dp), color = color) }
        },
        modifier = modifier.widthIn(min = 166.dp),
        onClick = click
    )
}

@Composable
internal fun PaperDialog(
    onDismissRequest: () -> Unit,
    confirmButton: (@Composable () -> Unit)?,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    dismissButton: (@Composable () -> Unit)? = null
) {
    Dialog(onDismissRequest, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val colors = MaterialTheme.colorScheme
        Surface(
            modifier = Modifier.padding(horizontal = 26.dp, vertical = 16.dp).widthIn(max = 404.dp)
                .fillMaxWidth(), shape = JournalStyle.panel, color = colors.surface,
            shadowElevation = 8.dp
        ) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (title != null) {
                    Box(Modifier.padding(top = 21.dp, bottom = 6.dp, start = 20.dp, end = 20.dp)
                        .semantics { heading() }) {
                        ProvideTextStyle(MaterialTheme.typography.titleMedium.copy(textAlign = TextAlign.Center), title)
                    }
                }
                if (text != null) {
                    Box(Modifier.fillMaxWidth().weight(1f, fill = false)
                        .padding(horizontal = 20.dp, vertical = 14.dp)) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium, text)
                    }
                }
                if (confirmButton != null) HorizontalDivider(thickness = JournalStyle.rule, color = colors.outlineVariant)
                if (confirmButton != null) Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (dismissButton != null) {
                        CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) {
                            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { dismissButton() }
                        }
                        VerticalDivider(Modifier.height(22.dp), thickness = JournalStyle.rule)
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { confirmButton() }
                }
            }
        }
    }
}

/** Quiet single-colour stationery for rooms where the user has no records yet. */
@Composable
internal fun EmptyJournal(section: Section, message: String, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val glyph = when (section) {
        Section.Review -> Glyph.History
        Section.Trash -> Glyph.Bin
        Section.Favorites -> Glyph.Heart
        Section.Search -> Glyph.Search
        else -> Glyph.Pen
    }
    Column(modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(width = 94.dp, height = 82.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.matchParentSize()) {
                val u = size.width / 94f
                val ink = colors.outline
                scale(u, pivot = Offset.Zero) {
                    val stroke = Stroke(1.5f, cap = StrokeCap.Round)
                    rotate(-10f, Offset(43f,40f)) {
                        drawRoundRect(colors.surfaceVariant, Offset(18f,13f), Size(48f,57f), CornerRadius(6f))
                        drawRoundRect(ink.copy(alpha = .45f), Offset(18f,13f), Size(48f,57f), CornerRadius(6f), style = stroke)
                    }
                    rotate(7f, Offset(48f,39f)) {
                        drawRoundRect(colors.surface, Offset(22f,10f), Size(51f,59f), CornerRadius(6f))
                        drawRoundRect(ink.copy(alpha = .65f), Offset(22f,10f), Size(51f,59f), CornerRadius(6f), style = stroke)
                        repeat(3) { y ->
                            drawLine(ink.copy(alpha = .5f), Offset(32f,27f+9*y), Offset(if (y<2) 59f else 45f, 27f+9*y), 1.6f, StrokeCap.Round)
                        }
                    }
                    drawCircle(colors.tertiary.copy(alpha = .54f), 3.5f, Offset(81f,17f))
                    drawCircle(colors.secondary.copy(alpha = .32f), 2.3f, Offset(8f,48f))
                }
            }
            Box(Modifier.align(Alignment.BottomEnd).padding(end = 5.dp, bottom = 1.dp).size(38.dp)
                .background(colors.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                Ink(glyph, color = colors.onPrimaryContainer)
            }
        }
        Spacer(Modifier.height(16.dp))
        if (section == Section.Home) {
            Text(tr("拾起时光，记录日常。", "拾起時光，記錄日常。", "Little moments, kept here."),
                style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            Spacer(Modifier.height(7.dp))
        }
        Text(message, color = colors.onSurfaceVariant,
            textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
    }
}
