package io.daytrace.app

import android.app.DatePickerDialog
import android.content.Context
import android.widget.NumberPicker
import android.view.ContextThemeWrapper
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle

internal fun chooseDay(context: Context, day: LocalDate, onChoose: (LocalDate) -> Unit) {
    DatePickerDialog(context, { _, y, m, d -> onChoose(LocalDate.of(y, m + 1, d)) },
        day.year, day.monthValue - 1, day.dayOfMonth).show()
}

@Composable
internal fun monthName(month: YearMonth) = month.format(
    DateTimeFormatter.ofPattern(tr("uuuu年M月", "uuuu年M月", "MMMM uuuu"), uiLocale())
)

@Composable
internal fun MonthLabel(month: YearMonth, compact: Boolean, onClick: () -> Unit) {
    Row(Modifier.clip(MaterialTheme.shapes.small).clickable(onClick = onClick)
        .padding(horizontal = 5.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        if (!compact) {
            DayStamp(Modifier.size(32.dp))
            Spacer(Modifier.width(9.dp))
        }
        Text(monthName(month), Modifier.weight(1f, fill = false),
            style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(Icons.Default.ArrowDropDown, null, Modifier.size(20.dp))
    }
}

@Composable
internal fun MonthHeading(month: YearMonth, underline: Boolean = true) {
    val names = listOf("一", "二", "三", "四", "五", "六", "七", "八", "九", "十", "十一", "十二")
    val chinese = names[month.monthValue - 1] + "月"
    Text(tr(chinese, chinese, month.month.getDisplayName(TextStyle.FULL, uiLocale())),
        Modifier.padding(start = 15.dp, top = 8.dp, bottom = 6.dp).drawBehind {
            if (underline) drawLine(JournalStyle.monthAccent, Offset(0f, size.height - 1.dp.toPx()),
                Offset(size.width, size.height - 1.dp.toPx()), 3.dp.toPx())
        }, fontWeight = FontWeight.Bold, fontSize = if (underline) 19.sp else 17.sp)
}

@Composable
internal fun DateNumber(day: LocalDate, today: LocalDate) {
    val active = today == day
    Box(Modifier.sizeIn(minWidth = 20.dp, minHeight = 20.dp)
        .background(if (active) JournalStyle.today else Color.Transparent, CircleShape),
        contentAlignment = Alignment.Center) {
        Text(day.dayOfMonth.toString(), style = MaterialTheme.typography.labelLarge,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            color = if (active) JournalStyle.onToday else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun MonthGrid(
    selected: LocalDate, today: LocalDate, days: Map<LocalDate, List<Entry>>,
    store: Store, onSelect: (LocalDate) -> Unit, open: (LocalDate) -> Unit
) {
    val locale = uiLocale()
    val start = YearMonth.of(1, 1)
    val target = (selected.year - 1) * 12 + selected.monthValue - 1
    val pager = rememberPagerState(target) { 9999 * 12 }
    LaunchedEffect(target) {
        if (target != pager.currentPage) pager.scrollToPage(target)
    }
    LaunchedEffect(pager.settledPage) {
        if (pager.settledPage != target) {
            val next = start.plusMonths(pager.settledPage.toLong())
            onSelect(next.atDay(selected.dayOfMonth.coerceAtMost(next.lengthOfMonth())))
        }
    }
    val action = tr("查看当天", "檢視當天", "Show day")
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        repeat(7) { n ->
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                val weekday = DayOfWeek.of(if (n == 0) 7 else n)
                Text(weekday.getDisplayName(TextStyle.SHORT, locale), maxLines = 1,
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    HorizontalPager(state = pager, verticalAlignment = Alignment.Top) { page ->
        val month = start.plusMonths(page.toLong())
        val shift = month.atDay(1).dayOfWeek.value % 7
        Column {
            MonthHeading(month)
            repeat((shift + month.lengthOfMonth() + 6) / 7) { week ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                    repeat(7) { col ->
                        val d = week * 7 + col - shift + 1
                        if (d !in 1..month.lengthOfMonth()) {
                            Spacer(Modifier.weight(1f))
                        } else {
                            val date = month.atDay(d)
                            val entries = days[date].orEmpty()
                            Column(
                                Modifier.weight(1f).clip(MaterialTheme.shapes.small)
                                    .clickable { open(date) }
                                    .semantics(mergeDescendants = true) { contentDescription = "$date · $action · ${entries.size}" }
                                    .padding(start = 2.dp, end = 2.dp, bottom = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                DateNumber(date, today)
                                Postage(date, entries, store, Modifier.widthIn(max = 68.dp).fillMaxWidth())
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun WeekStrip(day: LocalDate, today: LocalDate, choose: (LocalDate) -> Unit) {
    val start = LocalDate.of(1, 1, 1).minusDays(1)
    val target = ((day.toEpochDay() - start.toEpochDay()) / 7).toInt()
    val pager = rememberPagerState(target) {
        ((LocalDate.of(9999, 12, 31).toEpochDay() - start.toEpochDay()) / 7).toInt() + 1
    }
    LaunchedEffect(target) { if (target != pager.currentPage) pager.scrollToPage(target) }
    LaunchedEffect(pager.settledPage) {
        if (target != pager.settledPage) {
            val next = start.plusWeeks(pager.settledPage.toLong()).plusDays((day.dayOfWeek.value % 7).toLong())
            choose(next.coerceIn(LocalDate.of(1,1,1), LocalDate.of(9999,12,31)))
        }
    }
    HorizontalPager(state = pager) { page ->
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            repeat(7) { i ->
                val date = start.plusWeeks(page.toLong()).plusDays(i.toLong())
                val active = date == day
                Box(Modifier.weight(1f).heightIn(min = 48.dp)
                    .clickable(enabled = date.year in 1..9999) { choose(date) }
                    .semantics { contentDescription = date.toString(); selected = active },
                    contentAlignment = Alignment.Center) {
                    val colors = MaterialTheme.colorScheme
                    Box(Modifier.sizeIn(minWidth = 34.dp, minHeight = 34.dp)
                        .background(when {
                            active -> colors.primary
                            date == today -> JournalStyle.today
                            else -> Color.Transparent
                        }, CircleShape),
                        contentAlignment = Alignment.Center) {
                        Text(date.dayOfMonth.toString(), fontWeight = FontWeight.Bold,
                            color = when {
                                active -> colors.onPrimary
                                date == today -> JournalStyle.onToday
                                else -> colors.onSurface
                            })
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MonthSheet(initial: YearMonth, dismiss: () -> Unit, select: (YearMonth) -> Unit) {
    var year by rememberSaveable { mutableIntStateOf(initial.year) }
    var month by rememberSaveable { mutableIntStateOf(initial.monthValue) }
    // Native wheels otherwise inherit the Activity theme even if the journal is dark.
    val wheelStyle = if (MaterialTheme.colorScheme.surface.luminance() < .5f)
        android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar
    val yearLabel = tr("年份", "年份", "Year")
    val monthLabel = tr("月份", "月份", "Month")
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = dismiss) { Text(tr("取消", "取消", "Cancel")) }
            Text(tr("选择月份", "選擇月份", "Choose month"), fontWeight = FontWeight.Bold)
            TextButton(onClick = { select(YearMonth.of(year, month)) }) { Text(tr("确定", "確定", "Done")) }
        }
        Row(Modifier.fillMaxWidth().padding(bottom = 20.dp), horizontalArrangement = Arrangement.Center) {
            AndroidView(factory = { context ->
                NumberPicker(ContextThemeWrapper(context, wheelStyle)).apply {
                    contentDescription = yearLabel
                    minValue = 1
                    maxValue = 9999
                    value = year
                    wrapSelectorWheel = false
                    setOnValueChangedListener { _, _, next -> year = next }
                }
            }, modifier = Modifier.width(136.dp).height(174.dp))
            AndroidView(factory = { context ->
                NumberPicker(ContextThemeWrapper(context, wheelStyle)).apply {
                    contentDescription = monthLabel
                    minValue = 1
                    maxValue = 12
                    value = month
                    setOnValueChangedListener { _, _, next -> month = next }
                }
            }, modifier = Modifier.width(100.dp).height(174.dp))
        }
    }
}
