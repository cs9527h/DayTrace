package io.daytrace.app

import androidx.compose.foundation.*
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
    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
        Surface(onClick = action, shape = CircleShape, shadowElevation = 2.dp,
            color = MaterialTheme.colorScheme.surface, modifier = Modifier.size(40.dp)) {
            Box(contentAlignment = Alignment.Center) { icon() }
        }
    }
}

@Composable
internal fun BackAction(back: () -> Unit) {
    RoundAction(back) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, tr("返回","返回","Back")) }
}

@Composable
internal fun NewEntryButton(draft: Boolean, action: () -> Unit) {
    val label = if (draft) tr("继续草稿", "繼續草稿", "Resume draft") else tr("新建日记", "新增日記", "New entry")
    Surface(onClick = action, shape = CircleShape, color = MaterialTheme.colorScheme.primary,
        shadowElevation = 2.dp, modifier = Modifier.size(50.dp)) {
        Box(contentAlignment = Alignment.Center) {
            Icon(if (draft) Icons.Default.Edit else Icons.Default.Add, label, Modifier.size(if (draft) 23.dp else 32.dp))
        }
    }
}

@Composable
internal fun JournalNav(calendar: Boolean, draft: Boolean, choose: (Section) -> Unit, add: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surface) {
        Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(
            WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)).height(64.dp),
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
    val ink = if (active) colors.primary else colors.onSurface
    Box(Modifier.size(54.dp).selectable(active, role = Role.Tab, onClick = choose)
        .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(26.dp)) {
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
    }
}

@Composable
internal fun DayHeader(day: LocalDate, records: List<Entry>, store: Store) {
    Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
        .padding(horizontal = JournalStyle.pageInset, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Postage(day, records, store, Modifier.width(42.dp))
        val pattern = tr("M月d日 EEE", "M月d日 EEE", "MMM d, EEE")
        Text(day.format(DateTimeFormatter.ofPattern(pattern, uiLocale())), Modifier.padding(start = 16.dp),
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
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
                    Icon(if (entry.favorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                        if (entry.favorite) tr("取消收藏", "取消收藏", "Remove favorite") else tr("收藏", "收藏", "Favorite"),
                        Modifier.size(20.dp), tint = if (entry.favorite) MaterialTheme.colorScheme.tertiary else LocalContentColor.current)
                }
                RoundAction(edit) { Icon(Icons.Default.Edit, tr("编辑", "編輯", "Edit"), Modifier.size(19.dp)) }
                Box {
                    RoundAction({ menu = true }) { Icon(Icons.Default.MoreVert, tr("日记操作", "日記操作", "Entry options")) }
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
