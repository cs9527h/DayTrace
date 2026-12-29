package io.daytrace.app

import androidx.compose.foundation.*
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.*
import java.time.format.DateTimeFormatter

@Composable
internal fun RoundAction(action: () -> Unit, icon: @Composable () -> Unit) {
    val presses = remember { MutableInteractionSource() }
    val down by presses.collectIsPressedAsState()
    val size by animateFloatAsState(if (down) .9f else 1f, tween(Motion.Press), label = "tool press")
    Box(Modifier.size(48.dp).clip(CircleShape).clickable(
        interactionSource = presses, indication = LocalIndication.current, role = Role.Button, onClick = action
    ), contentAlignment = Alignment.Center) {
        Box(Modifier.graphicsLayer { scaleX = size; scaleY = size }) { icon() }
    }
}

@Composable
internal fun SearchInk(label: String?) {
    val ink = LocalContentColor.current
    Canvas(Modifier.size(22.dp).semantics { if (label != null) contentDescription = label }) {
        drawCircle(ink, 7.dp.toPx(), Offset(9.dp.toPx(), 9.dp.toPx()), style = Stroke(1.8.dp.toPx()))
        drawLine(ink, Offset(14.2.dp.toPx(),14.2.dp.toPx()), Offset(20.dp.toPx(),20.dp.toPx()),
            1.8.dp.toPx(),StrokeCap.Round)
    }
}

@Composable
internal fun MoreInk(label: String, tint: androidx.compose.ui.graphics.Color = LocalContentColor.current) {
    val ink = tint
    Canvas(Modifier.size(24.dp).semantics { contentDescription = label }) {
        for (i in -1..1) drawCircle(ink, 1.8.dp.toPx(), center + Offset((7*i).dp.toPx(),0f))
    }
}

@Composable
internal fun BackAction(back: () -> Unit) {
    RoundAction(back) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, tr("返回","返回","Back")) }
}

@Composable
internal fun NewEntryButton(draft: Boolean, action: () -> Unit) {
    val label = if (draft) tr("继续草稿", "繼續草稿", "Resume draft") else tr("新建日记", "新增日記", "New entry")
    val source = remember { MutableInteractionSource() }
    val down by source.collectIsPressedAsState()
    val amount by animateFloatAsState(if (down) .92f else 1f, tween(Motion.Press), label = "write press")
    Surface(onClick = action, shape = CircleShape, color = MaterialTheme.colorScheme.primary,
        interactionSource = source, modifier = Modifier.size(52.dp).graphicsLayer {
            scaleX = amount; scaleY = amount
        }) {
        Box(contentAlignment = Alignment.Center) {
            if (draft) Icon(Icons.Default.Edit, label, Modifier.size(21.dp))
            else {
                val ink = LocalContentColor.current
                Canvas(Modifier.size(24.dp).semantics { contentDescription = label }) {
                    drawLine(ink, Offset(0f, center.y), Offset(size.width, center.y), 2.dp.toPx(), StrokeCap.Round)
                    drawLine(ink, Offset(center.x, 0f), Offset(center.x, size.height), 2.dp.toPx(), StrokeCap.Round)
                }
            }
        }
    }
}

@Composable
internal fun JournalNav(calendar: Boolean, draft: Boolean, choose: (Section) -> Unit, add: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surface, modifier = Modifier.drawWithContent {
        drawContent()
        drawLine(colors.outlineVariant, Offset.Zero, Offset(size.width,0f), 1.dp.toPx())
    }) {
        Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(
            WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)).height(70.dp),
            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f),contentAlignment=Alignment.Center) { TabSymbol(true, calendar, tr("日历", "月曆", "Calendar")) { choose(Section.Calendar) } }
            Box(Modifier.weight(1f),contentAlignment=Alignment.Center) { NewEntryButton(draft, add) }
            Box(Modifier.weight(1f),contentAlignment=Alignment.Center) { TabSymbol(false, !calendar, tr("时间轴", "時間軸", "Timeline")) { choose(Section.Home) } }
        }
    }
}

@Composable
private fun TabSymbol(calendar: Boolean, active: Boolean, label: String, choose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val ink by animateColorAsState(if (active) colors.primary else colors.onSurfaceVariant,
        tween(Motion.State), label = "tab ink")
    val selected by animateFloatAsState(if (active) 1f else 0f, tween(Motion.State, easing = Motion.Ease),
        label = "tab position")
    Box(Modifier.size(56.dp).clip(CircleShape).selectable(active, role = Role.Tab, onClick = choose)
        .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(24.dp).graphicsLayer { translationY = -2.dp.toPx() * selected }) {
            val unit = size.width / 26
            withTransform({ scale(unit, unit, Offset.Zero) }) {
                if (calendar) {
                    drawRoundRect(ink, Offset(2f, 4f), Size(22f, 20f), CornerRadius(5f),
                        style = if (active) Fill else Stroke(2f))
                    listOf(8f, 18f).forEach { x ->
                        drawLine(ink, Offset(x, 2f), Offset(x, 6f), 2.2f, StrokeCap.Round)
                    }
                    val detail = if (active) colors.onPrimary else ink
                    drawLine(detail, Offset(3f, 10f), Offset(23f, 10f), 1.5f)
                    repeat(6) { i -> drawCircle(detail, 1.2f, Offset(7f + i % 3 * 6, 14f + i / 3 * 5)) }
                } else {
                    repeat(3) { i ->
                        val y = 5f + i * 8
                        drawCircle(ink, 2.7f, Offset(5f, y), style = if (active) Fill else Stroke(1.8f))
                        drawLine(ink, Offset(12f, y), Offset(if (i == 1) 19f else 23f, y), 2.3f, StrokeCap.Round)
                    }
                }
            }
        }
        Canvas(Modifier.align(Alignment.BottomCenter).padding(bottom = 5.dp).size(4.dp)) {
            drawCircle(ink, radius = size.minDimension * .5f * selected)
        }
    }
}

@Composable
internal fun DayHeader(day: LocalDate, records: List<Entry>, store: Store) {
    Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
        .padding(horizontal = JournalStyle.pageInset, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Postage(day, records, store, Modifier.width(35.dp))
        val pattern = tr("M月d日 EEE", "M月d日 EEE", "MMM d, EEE")
        Text(day.format(DateTimeFormatter.ofPattern(pattern, uiLocale())), Modifier.padding(start = 13.dp),
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun FavoriteInk(active: Boolean) {
    val colors = MaterialTheme.colorScheme
    val tint by animateColorAsState(if (active) colors.tertiary else colors.onSurfaceVariant,
        tween(Motion.State), label = "favorite ink")
    val amount by animateFloatAsState(if (active) 1.1f else 1f,
        tween(Motion.State, easing = Motion.Ease), label = "favorite size")
    Icon(if (active) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
        if (active) tr("取消收藏", "取消收藏", "Remove favorite") else tr("收藏", "收藏", "Favorite"),
        Modifier.size(20.dp).graphicsLayer { scaleX = amount; scaleY = amount }, tint = tint)
}

@Composable
internal fun DetailPage(
    entry: Entry, store: Store, back: () -> Unit, edit: () -> Unit, favorite: () -> Unit,
    remove: () -> Unit, onView: (List<String>, Int) -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    val date = Instant.ofEpochMilli(entry.time).atZone(ZoneId.of(entry.zone))
    val label = date.format(DateTimeFormatter.ofPattern(tr("uuuu年M月d日 EEE HH:mm", "uuuu年M月d日 EEE HH:mm",
        "EEE, MMM d, uuuu · HH:mm"), uiLocale()))
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)) {
                BackAction(back)
                Spacer(Modifier.weight(1f))
                RoundAction(favorite) {
                    FavoriteInk(entry.favorite)
                }
                RoundAction(edit) { Icon(Icons.Default.Edit, tr("编辑", "編輯", "Edit"), Modifier.size(19.dp)) }
                Box {
                    RoundAction({ menu = true }) { MoreInk(tr("日记操作", "日記操作", "Entry options")) }
                    DropdownMenu(menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem({ Text(tr("移入回收站", "移至回收筒", "Move to trash")) },
                            { menu = false; remove() })
                    }
                }
            }
            Column(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 740.dp)
                .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp)) {
                Text(listOf(label, entry.mood, entry.weather).filter(String::isNotBlank).joinToString("   "),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(18.dp))
                EntryBody(entry, store, onView, true)
            }
        }
    }
}
