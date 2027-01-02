package io.daytrace.app

import androidx.compose.animation.core.animateDpAsState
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider

/**
 * 全站图标共用描边：24 网格 1.7，圆头圆角。Ink / PreferenceIcon /
 * EditorTool / 底栏符号都用这一档，线条重心一致、不忽粗忽细。
 */
internal const val GlyphStroke = 1.7f

/** Shared drawing grid. Stroke endpoints and optical insets match the editor tools. */
internal enum class Glyph {
    Back, Close, Edit, Search, Arrow, Check, More, Archive, Bin, Heart, History,
    Settings, Restore, Tags, Expand, Save, Calendar, Adjust, Pen, Photo, Copy, Person, Share
}

@Composable
internal fun Ink(
    mark: Glyph, label: String? = null, modifier: Modifier = Modifier,
    color: Color = LocalContentColor.current, filled: Boolean = false
) {
    Canvas(modifier.size(22.dp).then(if (label == null) Modifier else Modifier.semantics {
        contentDescription = label
    })) {
        val pen = Stroke(width = GlyphStroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun line(x: Int, y: Int, a: Int, b: Int) =
            drawLine(color, Offset(x.toFloat(), y.toFloat()), Offset(a.toFloat(), b.toFloat()), pen.width, StrokeCap.Round)
        fun circle(x: Int, y: Int, r: Float) = drawCircle(color, r, Offset(x.toFloat(), y.toFloat()), style = pen)
        fun box(x: Float, y: Float, w: Float, h: Float, r: Float = 3f) =
            drawRoundRect(color, Offset(x, y), Size(w,h), CornerRadius(r), style = pen)
        fun curve(fill: Boolean = false, draw: Path.() -> Unit) =
            drawPath(Path().apply(draw), color, style = if (fill) Fill else pen)
        // One optical grid for every glyph: 1.7 stroke, round caps/joins,
        // content inside 3.5..20.5 (round shapes a touch wider, since a
        // circle reads smaller than a square of the same bounds).
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            when (mark) {
                // 包围盒居中于网格（8.4..15.6），在圆钮里不偏左。
                Glyph.Back -> curve { moveTo(15.6f, 4.8f); lineTo(8.4f, 12f); lineTo(15.6f, 19.2f) }
                Glyph.Close -> { line(6, 6, 18, 18); line(6, 18, 18, 6) }
                Glyph.Arrow -> curve { moveTo(6.5f, 9.5f); lineTo(12f, 15f); lineTo(17.5f, 9.5f) }
                Glyph.Check -> curve { moveTo(4f, 12.5f); lineTo(9.5f, 18f); lineTo(20f, 6f) }
                Glyph.More -> repeat(3) { drawCircle(color, 1.7f, Offset(5.5f + 6.5f * it, 12f)) }
                Glyph.Search -> {
                    drawCircle(color, 6.8f, Offset(10.5f, 10.5f), style = pen)
                    curve { moveTo(15.5f, 15.5f); lineTo(20.5f, 20.5f) }
                }
                Glyph.Calendar -> {
                    box(3.5f, 5f, 17f, 16f, 3.5f)
                    line(7, 3, 7, 7); line(17, 3, 17, 7)
                    curve { moveTo(3.5f, 10f); lineTo(20.5f, 10f) }
                    repeat(3) { drawCircle(color, 1.15f, Offset(7.5f + it * 4.5f, 15.5f)) }
                }
                Glyph.Bin -> {
                    curve { moveTo(3.5f, 6.5f); lineTo(20.5f, 6.5f) }
                    curve { moveTo(9.5f, 4f); lineTo(14.5f, 4f) }
                    line(10, 11, 10, 16); line(14, 11, 14, 16)
                    curve { moveTo(5.5f, 6.5f); lineTo(6.3f, 18.5f); quad(6.5f, 20.5f, 9f, 20.5f)
                        lineTo(15f, 20.5f); quad(17.5f, 20.5f, 17.7f, 18.5f); lineTo(18.5f, 6.5f) }
                }
                Glyph.Pen, Glyph.Edit -> {
                    if (mark == Glyph.Edit) curve {
                        moveTo(11f, 4f); lineTo(7.5f, 4f); quad(3.5f, 4f, 3.5f, 8f)
                        lineTo(3.5f, 16.5f); quad(3.5f, 20.5f, 7.5f, 20.5f)
                        lineTo(16f, 20.5f); quad(20f, 20.5f, 20f, 16.5f); lineTo(20f, 13f)
                    }
                    curve {
                        val u = if (mark == Glyph.Pen) 3.5f else 0f
                        moveTo(9f - u, 15f + u); lineTo(10f - u, 11f + u); lineTo(17.5f, 3.5f)
                        quad(19f, 2.2f, 20.3f, 3.5f); quad(21.5f, 4.8f, 20.3f, 6.2f)
                        lineTo(13f - u, 14f + u); close()
                    }
                    curve { moveTo(15.5f, 5.5f); lineTo(18.5f, 8.5f) }
                }
                Glyph.Heart -> curve(filled) {
                    moveTo(12f, 20.5f); cubicTo(10f, 18.8f, 3f, 14f, 3f, 9.3f)
                    cubicTo(3f, 4f, 8.8f, 2.4f, 12f, 6.8f)
                    cubicTo(15.2f, 2.4f, 21f, 4f, 21f, 9.3f)
                    cubicTo(21f, 14f, 14f, 18.8f, 12f, 20.5f); close()
                }
                Glyph.History, Glyph.Restore -> {
                    drawArc(color, 209f, 300f, false, Offset(3.5f, 3.5f), Size(17f, 17f), style = pen)
                    curve { moveTo(4f, 4f); lineTo(4f, 8.5f); lineTo(8.5f, 8.5f) }
                    if (mark == Glyph.History) curve {
                        moveTo(12f, 7.5f); lineTo(12f, 12f); lineTo(15.5f, 14f)
                    } else curve {
                        moveTo(12f, 9f); lineTo(12f, 16f)
                        moveTo(8.8f, 12.3f); lineTo(12f, 9.2f); lineTo(15.2f, 12.3f)
                    }
                }
                Glyph.Settings -> {
                    // Six-lobed dial, lobes inside the shared bounds.
                    curve {
                        moveTo(10.2f, 3.2f); lineTo(13.8f, 3.2f); lineTo(14.7f, 5.6f); lineTo(16.6f, 6.6f)
                        lineTo(19f, 6.2f); lineTo(20.8f, 9.4f); lineTo(19.2f, 11.2f)
                        lineTo(19.2f, 12.8f); lineTo(20.8f, 14.6f); lineTo(19f, 17.8f)
                        lineTo(16.6f, 17.4f); lineTo(14.7f, 18.4f); lineTo(13.8f, 20.8f)
                        lineTo(10.2f, 20.8f); lineTo(9.3f, 18.4f); lineTo(7.4f, 17.4f); lineTo(5f, 17.8f)
                        lineTo(3.2f, 14.6f); lineTo(4.8f, 12.8f); lineTo(4.8f, 11.2f); lineTo(3.2f, 9.4f)
                        lineTo(5f, 6.2f); lineTo(7.4f, 6.6f); lineTo(9.3f, 5.6f); close()
                    }
                    circle(12, 12, 3.2f)
                }
                Glyph.Tags -> {
                    curve {
                        moveTo(3.5f, 5f); quad(3.5f, 3.5f, 5f, 3.5f); lineTo(12f, 3.5f); lineTo(20.3f, 11.8f)
                        quad(21f, 12.5f, 20.3f, 13.2f); lineTo(13.2f, 20.3f); quad(12.5f, 21f, 11.8f, 20.3f)
                        lineTo(3.5f, 12f); close()
                    }
                    drawCircle(color, 1.35f, Offset(8.3f, 8.3f), style = pen)
                }
                Glyph.Expand -> curve {
                    moveTo(4.5f, 10f); lineTo(4.5f, 4.5f); lineTo(10f, 4.5f)
                    moveTo(19.5f, 14f); lineTo(19.5f, 19.5f); lineTo(14f, 19.5f)
                }
                Glyph.Archive -> {
                    box(3.5f, 4f, 17f, 4.5f, 1.6f)
                    curve { moveTo(5f, 8.5f); lineTo(5f, 18f); quad(5f, 20.5f, 7.5f, 20.5f)
                        lineTo(16.5f, 20.5f); quad(19f, 20.5f, 19f, 18f); lineTo(19f, 8.5f) }
                    curve { moveTo(10f, 13.5f); lineTo(14f, 13.5f) }
                }
                Glyph.Save -> {
                    curve { moveTo(12f, 3.5f); lineTo(12f, 14.5f)
                        moveTo(7.5f, 10f); lineTo(12f, 14.5f); lineTo(16.5f, 10f) }
                    curve { moveTo(4f, 15f); lineTo(4f, 17f); quad(4f, 20.5f, 7.5f, 20.5f)
                        lineTo(16.5f, 20.5f); quad(20f, 20.5f, 20f, 17f); lineTo(20f, 15f) }
                }
                Glyph.Adjust -> {
                    curve { moveTo(3.5f, 7.5f); lineTo(6.5f, 7.5f) }
                    drawCircle(color, 2.6f, Offset(9.5f, 7.5f), style = pen)
                    curve { moveTo(12.5f, 7.5f); lineTo(20.5f, 7.5f) }
                    curve { moveTo(3.5f, 16.5f); lineTo(11.5f, 16.5f) }
                    drawCircle(color, 2.6f, Offset(14.5f, 16.5f), style = pen)
                    curve { moveTo(17.5f, 16.5f); lineTo(20.5f, 16.5f) }
                }
                Glyph.Photo -> {
                    box(3.5f, 4.5f, 17f, 15f, 3.5f)
                    drawCircle(color, 1.5f, Offset(8.5f, 9.5f))
                    curve { moveTo(4f, 16.8f); lineTo(8.5f, 12.8f); lineTo(11.3f, 15.3f)
                        lineTo(16.3f, 10.3f); lineTo(20f, 14.3f) }
                }
                Glyph.Copy -> {
                    box(4f, 8f, 13f, 13f, 3f)
                    curve { moveTo(8.5f, 8f); lineTo(8.5f, 6f); quad(8.5f, 3.5f, 11f, 3.5f)
                        lineTo(17.5f, 3.5f); quad(20f, 3.5f, 20f, 6f); lineTo(20f, 15.5f) }
                }
                Glyph.Share -> {
                    curve { moveTo(7.6f, 10.8f); lineTo(15.4f, 6.7f)
                        moveTo(7.6f, 13.2f); lineTo(15.4f, 17.3f) }
                    drawCircle(color, 2.7f, Offset(5.5f, 12f), style = pen)
                    drawCircle(color, 2.7f, Offset(17.5f, 5.5f), style = pen)
                    drawCircle(color, 2.7f, Offset(17.5f, 18.5f), style = pen)
                }
                Glyph.Person -> {
                    drawCircle(color, 3.4f, Offset(12f, 8f), style = pen)
                    curve { moveTo(5f, 20f); cubicTo(5.8f, 15.8f, 8.7f, 14.2f, 12f, 14.2f)
                        cubicTo(15.3f, 14.2f, 18.2f, 15.8f, 19f, 20f) }
                }
            }
        }
    }
}

private fun Path.quad(x: Float, y: Float, ex: Float, ey: Float) = quadraticTo(x,y,ex,ey)

/**
 * 全站开关（设置/同步/渠道表单共用）：46×28，轨道带描边，
 * 开=主色轨道+白钮对勾，关=浅轨道+钮心小点，状态不只靠颜色。
 * 纯视觉，点按与无障碍由所在行 toggleable 承担。
 */
@Composable
internal fun PaperSwitch(checked: Boolean, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    val reduced = rememberReducedMotion()
    val fraction by animateFloatAsState(if (checked) 1f else 0f,
        tween(if (reduced) 0 else Motion.State, easing = Motion.Ease), label = "switch position")
    Canvas(Modifier.size(width = 46.dp, height = 28.dp).graphicsLayer {
        alpha = if (enabled) 1f else .45f
    }) {
        val f = fraction
        val r = size.height / 2f
        drawRoundRect(lerp(colors.surfaceVariant, colors.primary, f),
            cornerRadius = CornerRadius(r))
        val ring = 1.dp.toPx()
        drawRoundRect(lerp(colors.outline.copy(alpha = .55f), colors.primary, f),
            topLeft = Offset(ring / 2, ring / 2),
            size = Size(size.width - ring, size.height - ring),
            cornerRadius = CornerRadius(r - ring / 2), style = Stroke(ring))
        val knob = Offset(r + f * (size.width - size.height), r)
        val knobR = r - 3.dp.toPx()
        drawCircle(Color.Black.copy(alpha = .12f), knobR, knob + Offset(0f, .8.dp.toPx()))
        drawCircle(lerp(colors.surface, colors.onPrimary, f), knobR, knob)
        if (f > .02f) {
            val u = knobR / 11f
            drawPath(Path().apply {
                moveTo(knob.x - 4.6f * u, knob.y + .4f * u)
                lineTo(knob.x - 1.4f * u, knob.y + 3.6f * u)
                lineTo(knob.x + 4.8f * u, knob.y - 3.8f * u)
            }, colors.primary.copy(alpha = f),
                style = Stroke(GlyphStroke * u * 1.1f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        if (f < .98f) drawCircle(colors.onSurfaceVariant.copy(alpha = (1f - f) * .75f),
            1.7.dp.toPx(), knob)
    }
}

@Composable
internal fun RoundAction(
    action: () -> Unit, lifted: Boolean = true,
    icon: @Composable () -> Unit
) {
    val presses = remember { MutableInteractionSource() }
    val down by presses.collectIsPressedAsState()
    val amount = animateFloatAsState(if (down) .95f else 1f,
        tween(Motion.Press, easing = Motion.Ease), label = "press")
    // Pressing settles the disc onto the paper: a small scale change plus
    // the shadow closing up reads as weight, where a deep shrink read as
    // rubber.
    val lift by animateDpAsState(if (down) 1.dp else 2.dp,
        tween(Motion.Press, easing = Motion.Ease), label = "press lift")
    val colors = MaterialTheme.colorScheme
    // A clipped ripple keeps press feedback visible even when the user has
    // removed animations and the scale below snaps instead of easing.
    Box(Modifier.size(48.dp).clip(CircleShape).clickable(
        interactionSource = presses, indication = ripple(), role = Role.Button, onClick = action
    ), contentAlignment = Alignment.Center) {
        val face = if (!lifted) Modifier else Modifier
            .shadow(lift, CircleShape, ambientColor = Color.Black.copy(alpha = .10f), spotColor = Color.Black.copy(alpha = .16f))
            .background(colors.surface, CircleShape)
        Box(Modifier.size(38.dp).graphicsLayer {
            scaleX = amount.value
            scaleY = scaleX
        }.then(face), contentAlignment = Alignment.Center) { icon() }
    }
}

@Composable
internal fun PaperMenu(expanded: Boolean, onDismissRequest: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    // A Material dropdown cross-fades its whole window on both entry and exit.
    // Mount an opaque, focusable popup only while it owns the anchor.
    if (!expanded) return
    val colors = MaterialTheme.colorScheme
    androidx.compose.ui.window.Popup(
        alignment = Alignment.TopEnd, onDismissRequest = onDismissRequest,
        properties = androidx.compose.ui.window.PopupProperties(focusable = true)
    ) {
        Surface(Modifier.padding(6.dp).widthIn(min = 184.dp, max = 300.dp).popMotion(),
            shape = JournalStyle.group, color = colors.surface, shadowElevation = 6.dp,
            border = BorderStroke(JournalStyle.rule, colors.outlineVariant)) {
            Column(Modifier.width(IntrinsicSize.Max).verticalScroll(rememberScrollState())
                .padding(vertical = 6.dp), content = content)
        }
    }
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
        modifier = modifier.widthIn(min = 172.dp).heightIn(min = 48.dp),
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
        // No window enter/exit animation: it ghosted the page behind
        // and made back feel like it paused.
        (LocalView.current.parent as? DialogWindowProvider)?.window
            ?.setWindowAnimations(0)
        val colors = MaterialTheme.colorScheme
        Surface(
            modifier = Modifier.padding(horizontal = 26.dp, vertical = 16.dp).widthIn(max = 404.dp)
                .fillMaxWidth().popMotion(), shape = JournalStyle.panel, color = colors.surface,
            shadowElevation = 5.dp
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
