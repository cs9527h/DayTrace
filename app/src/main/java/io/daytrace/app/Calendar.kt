package io.daytrace.app

import android.app.DatePickerDialog
import android.content.Context
import android.widget.NumberPicker
import android.view.ContextThemeWrapper
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle

internal fun chooseDay(context: Context, day: LocalDate, dark: Boolean, onChoose: (LocalDate) -> Unit) {
    val style = if (dark) R.style.JournalDialogDark else R.style.JournalDialog
    DatePickerDialog(context, style, { _, y, m, d -> onChoose(LocalDate.of(y, m + 1, d)) },
        day.year, day.monthValue - 1, day.dayOfMonth).show()
}

@Composable
internal fun monthName(month: YearMonth): String {
    val pattern = tr("uuuu年M月", "uuuu年M月", "MMMM uuuu")
    val locale = uiLocale()
    // The masthead recomposes on scroll-adjacent state; do not rebuild a
    // formatter for the same month and language every time.
    return remember(month, pattern, locale) {
        month.format(DateTimeFormatter.ofPattern(pattern, locale))
    }
}

/**
 * 顶栏年月（照旅人节奏）：滚动时平滑收缩并向中间靠拢，
 * 但容器高度恒定、只做图层缩放平移——布局高度一变，
 * Scaffold 内容区跟着变，列表与邮票就会跳、会晃。
 * 年月始终跟随当前滚动到的月份，星期栏单份固定在其下。
 */
@Composable
internal fun MonthMasthead(month: YearMonth, state: LazyListState, timeline: Boolean, pick: () -> Unit) {
    val travel = with(LocalDensity.current) { 72.dp.toPx() }
    fun collapse(): Float {
        val first = if (timeline) 2 else 0
        val progress = when {
            state.firstVisibleItemIndex < first -> 0f
            state.firstVisibleItemIndex > first -> 1f
            else -> (state.firstVisibleItemScrollOffset / travel).coerceIn(0f, 1f)
        }
        return progress * progress * (3f - 2f * progress)
    }
    Layout(
        modifier = Modifier.fillMaxWidth().height(52.dp)
            .clip(JournalStyle.field).clickable(onClick = pick),
        content = {
            Text(monthName(month), Modifier.titleFade(month),
                style = MaterialTheme.typography.headlineSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Ink(Glyph.Arrow, modifier = Modifier.size(16.dp))
        }
    ) { parts, constraints ->
        val free = constraints.copy(minWidth = 0, minHeight = 0)
        val arrow = parts[1].measure(free)
        val inset = 6.dp.roundToPx()
        val room = (free.maxWidth - 3 * inset - arrow.width).coerceAtLeast(1)
        val title = parts[0].measure(free.copy(maxWidth = (room * 1.5f).roundToInt()))
        val c = collapse()
        val fit = room.toFloat() / title.width.coerceAtLeast(1)
        // 收缩到约六成半，与旅人滚动后居中小年月一致；不改布局尺寸。
        val scale = minOf(1f, fit) * (1f - .36f * c)
        val titleWidth = (title.width * scale).roundToInt()
        val arrowGap = 2 * inset
        val groupWidth = titleWidth + arrowGap + arrow.width
        // 向中间靠拢：左对齐位置与居中位置之间按收缩进度插值。
        val leftX = inset
        val centerX = ((free.maxWidth - groupWidth) / 2).coerceAtLeast(leftX)
        val x = (leftX + (centerX - leftX) * c).roundToInt()
        // 滚动收缩时标题实际位置上移（容器高度不变，不晃列表），
        // 点击区域随标题一起走，与旅人顶栏收缩一致。缩放以中心为
        // 原点会把视觉顶边向下推 title.height*(1-scale)/2，上移量
        // 必须先补偿这段，否则字号放大时标题顶边不升反降。
        val lift = (title.height * (1f - scale) / 2f + 5.dp.roundToPx() * c).roundToInt()
        layout(free.maxWidth, 52.dp.roundToPx()) {
            title.placeRelativeWithLayer(x, (52.dp.roundToPx() - title.height) / 2 - lift) {
                scaleX = scale
                scaleY = scale
                transformOrigin = TransformOrigin(0f, .5f)
            }
            arrow.placeRelative(
                x + titleWidth + arrowGap,
                (52.dp.roundToPx() - arrow.height) / 2 - lift
            )
        }
    }
}

@Composable
internal fun MonthLabel(month: YearMonth, onClick: () -> Unit) {
    Row(Modifier.clip(JournalStyle.field).clickable(onClick = onClick)
        .heightIn(min = 48.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(monthName(month), Modifier.weight(1f, fill = false).titleFade(month),
            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(6.dp))
        Ink(Glyph.Arrow, modifier = Modifier.size(16.dp))
    }
}

@Composable
internal fun MonthHeading(month: YearMonth, currentYear: Int) {
    val cn = arrayOf("一月","二月","三月","四月","五月","六月","七月","八月","九月","十月","十一月","十二月")
    val name = cn[month.monthValue - 1]
    Column(Modifier.fillMaxWidth()
        .background(MaterialTheme.colorScheme.background)
        .padding(start = 18.dp, top = 16.dp, bottom = 10.dp)) {
        // A timeline spanning years must not show bare month names, but the
        // year rides as a quiet suffix: one fused "September 2024" string
        // would duplicate the masthead title verbatim.
        Row(verticalAlignment = Alignment.Bottom) {
            Text(tr(name, name,
                    month.month.getDisplayName(TextStyle.FULL, uiLocale())),
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            if (month.year != currentYear) {
                Spacer(Modifier.width(8.dp))
                Text(tr("${month.year}年", "${month.year}年", "${month.year}"),
                    Modifier.padding(bottom = 4.dp),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.padding(top = 5.dp).width(32.dp).height(3.5.dp)
            .background(JournalStyle.today, RoundedCornerShape(50)))
    }
}

@Composable
internal fun DateNumber(day: LocalDate, today: LocalDate, filled: Boolean = true, chosen: Boolean = false) {
    val active = today == day
    val ink = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelMedium
    val diameter = with(LocalDensity.current) { style.lineHeight.toDp() + 3.dp }.coerceAtLeast(21.dp)
    val highlight = when {
        active -> JournalStyle.today
        // The last-opened day is a pale wash; solid green is reserved for
        // the one primary action on screen.
        chosen -> ink.primaryContainer
        else -> Color.Transparent
    }
    Box(Modifier.size(diameter).background(highlight, CircleShape), contentAlignment = Alignment.Center) {
        Text(day.dayOfMonth.toString(), style = style,
            fontWeight = if (filled || active || chosen) FontWeight.Medium else FontWeight.Normal,
            color = when {
                active -> JournalStyle.onToday
                chosen -> ink.onPrimaryContainer
                filled -> ink.onSurfaceVariant
                else -> ink.onSurfaceVariant.copy(alpha = .84f)
            })
    }
}

/** Row zero is the first week of this month. Later months have one extra heading. */
internal class CalendarMonths(val start: YearMonth) {
    private val count = 100 * 12
    val end: YearMonth = start.plusMonths(count - 1L)
    private val offsets = IntArray(count + 1).apply {
        for (i in 0 until count) {
            val month = start.plusMonths(i.toLong())
            val weeks = (month.atDay(1).dayOfWeek.value % 7 + month.lengthOfMonth() + 6) / 7
            this[i + 1] = this[i] + weeks + 1
        }
    }
    val size get() = offsets.last()
    fun index(month: YearMonth): Int {
        val i = (month.year - start.year) * 12 + month.monthValue - start.monthValue
        return offsets[i.coerceIn(0, count - 1)]
    }
    fun monthAt(row: Int): YearMonth {
        val match = offsets.binarySearch(row.coerceIn(0, size - 1))
        return start.plusMonths((if (match >= 0) match else -match - 2).toLong())
    }
    fun weekAt(row: Int, month: YearMonth = monthAt(row)): Int =
        row - index(month) - 1
}

@Composable
internal fun WeekdayRow() {
    val locale = uiLocale()
    val colors = MaterialTheme.colorScheme
    // 单份固定星期栏：不透明底、高度恒定，月份标题与日期
    // 从其下方干净滚过，不透叠、不重复出现第二份。
    Row(
        Modifier.fillMaxWidth().height(36.dp)
            .background(colors.background)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        repeat(7) { n ->
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                val name = DayOfWeek.of(if (n == 0) 7 else n).getDisplayName(TextStyle.SHORT, locale)
                val title = if (LocalDensity.current.fontScale > 1.3f) "日一二三四五六"[n].toString()
                    else "周" + "日一二三四五六"[n]
                Text(tr(title, title, name),
                    maxLines = 1, style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant.copy(alpha = .88f),
                    fontWeight = FontWeight.Medium)
            }
        }
    }
}

internal fun LazyListScope.calendarMonths(
    state: LazyListState,
    months: CalendarMonths,
    today: LocalDate, days: Map<LocalDate, List<Entry>>,
    store: Store, face: Dp, marked: LocalDate?, open: (LocalDate) -> Unit,
    quick: (LocalDate) -> Unit
) {
    items(months.size, key = { "cal-${months.start}-$it" },
        contentType = { if (months.weekAt(it) < 0) "month" else "week" }) { at ->
        val month = months.monthAt(at)
        val week = months.weekAt(at, month)
        if (week < 0) MonthHeading(month, today.year)
        else CalendarWeek(state, at, month, week, today, days, store, face, marked, open, quick)
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun CalendarWeek(
    state: LazyListState, row: Int,
    month: YearMonth, week: Int, today: LocalDate, days: Map<LocalDate, List<Entry>>,
    store: Store, face: Dp, marked: LocalDate?, open: (LocalDate) -> Unit,
    quick: (LocalDate) -> Unit
) {
    val locale = uiLocale()
    val shift = month.atDay(1).dayOfWeek.value % 7
    val action = tr("查看当天", "檢視當天", "Show day")
    val quickLabel = tr("快速记录", "快速記錄", "Quick entry")
    val haptics = LocalHapticFeedback.current
    // Spoken dates, formatted once per week instead of an ISO string
    // TalkBack reads out digit by digit.
    val dayPattern = tr("uuuu年M月d日 EEE", "uuuu年M月d日 EEE", "EEE, d MMM uuuu")
    val dayLabels = remember(month, week, dayPattern, locale) {
        val format = DateTimeFormatter.ofPattern(dayPattern, locale)
        (0..6).map { col ->
            val d = week * 7 + col - shift + 1
            if (d in 1..month.lengthOfMonth()) month.atDay(d).format(format) else ""
        }
    }
    Row(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 16.dp)
    ) {
        repeat(7) { col ->
            val d = week * 7 + col - shift + 1
            if (d !in 1..month.lengthOfMonth()) {
                Spacer(Modifier.weight(1f))
            } else {
                val date = month.atDay(d)
                val entries = days[date].orEmpty()
                val chosen = date == marked && date != today
                Column(
                    Modifier.weight(1f).clip(MaterialTheme.shapes.small)
                        .combinedClickable(onClick = { open(date) },
                            onLongClickLabel = quickLabel,
                            onLongClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                quick(date)
                            })
                        .semantics(mergeDescendants = true) {
                            contentDescription = "${dayLabels[col]} · $action · ${entries.size}"
                            this.selected = chosen
                            onLongClick(quickLabel) { quick(date); true }
                        }
                        .padding(start = 3.dp, end = 3.dp, bottom = 13.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    DateNumber(date, today, entries.isNotEmpty(), chosen)
                    Spacer(Modifier.height(4.dp))
                    Postage(date, entries, store, Modifier.width(face).graphicsLayer {
                        // 邮票随滚动微缩放：只在绘制层读滚动位置，
                        // 不触发重组；靠近视口中心略大，边缘略小。
                        val info = state.layoutInfo
                        val item = info.visibleItemsInfo.firstOrNull { it.index == row }
                        val scale = if (item == null) 1f else {
                            val center = (info.viewportStartOffset + info.viewportEndOffset) / 2f
                            val distance = kotlin.math.abs(item.offset + item.size / 2f - center)
                            val span = (info.viewportEndOffset - info.viewportStartOffset).coerceAtLeast(1)
                            1f - .045f * (distance / span).coerceIn(0f, 1f)
                        }
                        scaleX = scale
                        scaleY = scale
                    })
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
    val colors = MaterialTheme.colorScheme
    val locale = uiLocale()
    HorizontalPager(state = pager) { page ->
        val dayPattern = tr("uuuu年M月d日 EEE", "uuuu年M月d日 EEE", "EEE, d MMM uuuu")
        val dayLabels = remember(page, dayPattern, locale) {
            val format = DateTimeFormatter.ofPattern(dayPattern, locale)
            (0..6).map { start.plusWeeks(page.toLong()).plusDays(it.toLong()).format(format) }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            repeat(7) { i ->
                val date = start.plusWeeks(page.toLong()).plusDays(i.toLong())
                val active = date == day
                Box(Modifier.weight(1f).heightIn(min = 48.dp)
                    .clickable(enabled = date.year in 1..9999) { choose(date) }
                    .semantics { contentDescription = dayLabels[i]; selected = active },
                    contentAlignment = Alignment.Center) {
                    // Selected is a pale wash ringed in pine; today keeps its
                    // orange fill, and the ring still marks it when selected.
                    Box(Modifier.sizeIn(minWidth = 34.dp, minHeight = 34.dp)
                        .background(when {
                            date == today -> JournalStyle.today
                            active -> colors.primaryContainer
                            else -> Color.Transparent
                        }, CircleShape)
                        .then(if (active) Modifier.border(1.5.dp, colors.primary, CircleShape)
                            else Modifier),
                        contentAlignment = Alignment.Center) {
                        Text(date.dayOfMonth.toString(), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
                            color = when {
                                date == today -> JournalStyle.onToday
                                active -> colors.onPrimaryContainer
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
internal fun MonthSheet(initial: YearMonth, dismiss: () -> Unit, select: (YearMonth) -> Unit,
    calendar: CalendarMonths? = null) {
    // Keyed by the month being opened: unkeyed saveable state survives
    // dismissal, so reopening from another month restored the last pick
    // instead of the month on screen. Rotation within one opening still
    // keeps the wheels where the user left them.
    var year by rememberSaveable(initial) { mutableIntStateOf(initial.year) }
    var month by rememberSaveable(initial) { mutableIntStateOf(initial.monthValue) }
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
                    minValue = calendar?.start?.year ?: 1
                    maxValue = calendar?.end?.year ?: 9999
                    wrapSelectorWheel = false
                    setOnValueChangedListener { _, _, next ->
                        year = next
                        if (calendar != null) month = month.coerceIn(
                            if (next == calendar.start.year) calendar.start.monthValue else 1,
                            if (next == calendar.end.year) calendar.end.monthValue else 12)
                    }
                }
            }, update = { if (it.value != year) it.value = year },
                modifier = Modifier.width(136.dp).height(174.dp))
            AndroidView(factory = { context ->
                NumberPicker(ContextThemeWrapper(context, wheelStyle)).apply {
                    contentDescription = monthLabel
                    minValue = 1
                    maxValue = 12
                    setOnValueChangedListener { _, _, next -> month = next }
                }
            }, update = {
                val min = calendar?.start?.takeIf { m -> m.year == year }?.monthValue ?: 1
                val max = calendar?.end?.takeIf { m -> m.year == year }?.monthValue ?: 12
                if (it.minValue != min) it.minValue = min
                if (it.maxValue != max) it.maxValue = max
                if (it.value != month) it.value = month
            },
                modifier = Modifier.width(100.dp).height(174.dp))
        }
    }
}
