package io.daytrace.app

import android.app.DatePickerDialog
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.launch
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle

internal fun chooseDay(context: Context, day: LocalDate, onChoose: (LocalDate) -> Unit) {
    DatePickerDialog(context, { _, y, m, d -> onChoose(LocalDate.of(y, m + 1, d)) },
        day.year, day.monthValue - 1, day.dayOfMonth).show()
}

@Composable
internal fun DayStamp(modifier: Modifier, style: Int = 0) {
    val ink = MaterialTheme.colorScheme.primary
    val sun = MaterialTheme.colorScheme.tertiary
    Canvas(modifier) {
        val u = size.minDimension / 32
        drawCircle(ink.copy(alpha = .09f), 16 * u)
        drawCircle(sun, 4.8f * u, Offset((if (style % 2 == 0) 21f else 12f) * u, 10 * u))
        val hill = Path().apply {
            moveTo(3 * u, 21 * u)
            cubicTo(11 * u, 6 * u, 17 * u, 27 * u, 29 * u, 16 * u)
        }
        drawPath(hill, ink, style = Stroke(2 * u))
        drawLine(ink, Offset(8 * u, 25 * u), Offset(23 * u, 25 * u), 1.6f * u)
    }
}

@Composable
internal fun MonthGrid(
    selected: LocalDate,
    today: LocalDate,
    days: Map<LocalDate, List<Entry>>,
    store: Store,
    onSelect: (LocalDate) -> Unit,
    onNew: (LocalDate) -> Unit
) {
    val context = LocalContext.current
    val locale = uiLocale()
    val scope = rememberCoroutineScope()
    val start = YearMonth.of(1, 1)
    val chosen = YearMonth.from(selected)
    val target = (selected.year - 1) * 12 + selected.monthValue - 1
    val pager = rememberPagerState(target) { 9999 * 12 }
    val month = start.plusMonths(pager.currentPage.toLong())
    LaunchedEffect(chosen) {
        if (target != pager.currentPage) pager.scrollToPage(target)
    }
    LaunchedEffect(pager.settledPage) {
        if (pager.settledPage != target) {
            val next = start.plusMonths(pager.settledPage.toLong())
            onSelect(next.atDay(selected.dayOfMonth.coerceAtMost(next.lengthOfMonth())))
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { chooseDay(context, selected, onSelect) }) {
                Text(month.format(DateTimeFormatter.ofPattern(
                    tr("uuuu 年 M 月", "uuuu 年 M 月", "MMMM uuuu"), locale
                )), style = MaterialTheme.typography.titleMedium)
            }
            Spacer(Modifier.weight(1f))
            IconButton(enabled = pager.currentPage > 0, onClick = {
                scope.launch { pager.animateScrollToPage(pager.currentPage - 1) }
            }) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, tr("上个月", "上個月", "Previous month")) }
            IconButton(enabled = pager.currentPage < pager.pageCount - 1, onClick = {
                scope.launch { pager.animateScrollToPage(pager.currentPage + 1) }
            }) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, tr("下个月", "下個月", "Next month")) }
        }
        Row {
            DayOfWeek.values().forEach {
                Box(Modifier.weight(1f).height(30.dp), contentAlignment = Alignment.Center) {
                    Text(it.getDisplayName(TextStyle.NARROW, locale),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        HorizontalPager(state = pager, verticalAlignment = Alignment.Top) { page ->
            val visible = start.plusMonths(page.toLong())
            val shift = visible.atDay(1).dayOfWeek.value - 1
            Column {
                repeat((shift + visible.lengthOfMonth() + 6) / 7) { week ->
                    Row {
                        repeat(7) { col ->
                            val d = week * 7 + col - shift + 1
                            if (d !in 1..visible.lengthOfMonth()) {
                                Spacer(Modifier.weight(1f))
                            } else {
                                val date = visible.atDay(d)
                                val entries = days[date].orEmpty()
                                val photo = entries.firstNotNullOfOrNull { it.photos.firstOrNull() }
                                val hint = if (entries.isEmpty()) tr("新建日记", "新增日記", "New entry")
                                    else tr("查看日记", "檢視日記", "Show entries")
                                val active = date == selected
                                val color = MaterialTheme.colorScheme
                                Column(
                                    Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                                        .background(if (active) color.primaryContainer else color.background)
                                        .clickable { onSelect(date); if (entries.isEmpty()) onNew(date) }
                                        .semantics(mergeDescendants = true) {
                                            contentDescription = "$date · $hint"
                                            this.selected = active
                                        }.padding(vertical = 4.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(d.toString(), color = when {
                                        active -> color.onPrimaryContainer
                                        date == today -> color.primary
                                        else -> color.onBackground
                                    }, style = if (today == date) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium)
                                    val mark = Modifier.size(23.dp)
                                    when {
                                        photo != null -> AsyncImage(
                                            store.thumb(photo), null, mark.clip(CircleShape),
                                            contentScale = ContentScale.Crop
                                        )
                                        entries.isNotEmpty() -> DayStamp(mark, d)
                                        date == today -> Box(mark, contentAlignment = Alignment.Center) {
                                            Box(Modifier.size(5.dp).background(color.primary, CircleShape))
                                        }
                                        else -> Spacer(mark)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
