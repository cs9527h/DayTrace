package io.daytrace.app

import android.app.DatePickerDialog
import android.content.Context
import android.widget.NumberPicker
import android.view.ContextThemeWrapper
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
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

/** One title moves with the finger, from the first list row into the toolbar.
 * The scroll offset is read only during measurement/placement. In particular no
 * second month, clickable target, animation clock or lazy layout has to survive
 * switching tabs. The label never intersects the actual measured toolbar actions.
 */
@Composable
internal fun MonthMasthead(
    month: YearMonth, state: LazyListState, toolbarSpace: State<Int>, insets: WindowInsets, pick: () -> Unit
) {
    val density = LocalDensity.current
    val travel = with(density) { JournalStyle.monthRow.toPx() }
    fun collapse() = if (state.firstVisibleItemIndex > 0) 1f
        else (state.firstVisibleItemScrollOffset / travel).coerceIn(0f, 1f)
    Box(Modifier.fillMaxWidth().windowInsetsPadding(insets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
        contentAlignment = Alignment.TopCenter) {
        // Opaque toolbar strip: scrolling month headings and date rows pass
        // under solid paper, never ghosting through the compact title.
        Box(Modifier.fillMaxWidth().height(54.dp)
            .background(MaterialTheme.colorScheme.surface))
        Box(Modifier.fillMaxWidth().height(54.dp), contentAlignment = Alignment.BottomCenter) {
            HorizontalDivider(thickness = JournalStyle.rule,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .55f))
        }
        Box(Modifier.widthIn(max = 740.dp).fillMaxWidth().height(112.dp).padding(horizontal = 13.dp)) {
            Layout(
                modifier = Modifier.offset {
                    IntOffset(0, (54.dp.toPx() - 51.dp.toPx() * collapse()).roundToInt())
                }.clip(JournalStyle.field).clickable(onClick = pick),
                content = {
                    DayStamp(Modifier.size(32.dp))
                    Text(monthName(month), style = MaterialTheme.typography.headlineSmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Ink(Glyph.Arrow, modifier = Modifier.size(16.dp))
                }
            ) { parts, constraints ->
                val free = constraints.copy(minWidth = 0, minHeight = 0)
                val logo = parts[0].measure(free)
                val arrow = parts[2].measure(free)
                val indent = logo.width + 9.dp.roundToPx()
                val ends = 14.dp.roundToPx() + arrow.width
                val title = parts[1].measure(free.copy(maxWidth = (free.maxWidth - indent - ends).coerceAtLeast(1)))
                val compactRoom = (toolbarSpace.value - ends - 4.dp.roundToPx()).coerceAtLeast(1)
                // Cap at 21sp so a short title stays readable once compact,
                // but never force a floor: a long title must still shrink to
                // fit the measured room or it would run under "Today".
                val scaleTo = minOf(21f / 28f, compactRoom.toFloat() / title.width.coerceAtLeast(1))
                val t = collapse()
                val scale = 1f - (1f - scaleTo) * t
                val x = 4.dp.roundToPx() + (indent * (1f - t)).roundToInt()
                val w = (title.width * scale).roundToInt()
                val h = maxOf(48.dp.roundToPx(), (title.height * scale).roundToInt())
                layout(x + w + ends - 4.dp.roundToPx(), h) {
                    logo.placeRelativeWithLayer(4.dp.roundToPx(), (h - logo.height)/2) {
                        scaleX = 1f - t
                        scaleY = scaleX
                        transformOrigin = TransformOrigin(0f, .5f)
                        alpha = (1f - 1.45f * t).coerceAtLeast(0f)
                    }
                    title.placeRelativeWithLayer(x, (h - title.height)/2) {
                        scaleX = scale
                        scaleY = scale
                        transformOrigin = TransformOrigin(0f, .5f)
                    }
                    arrow.placeRelative(x + w + 6.dp.roundToPx(), (h - arrow.height)/2)
                }
            }
        }
    }
}

@Composable
internal fun MonthLabel(month: YearMonth, onClick: () -> Unit) {
    Row(Modifier.clip(JournalStyle.field).clickable(onClick = onClick)
        .heightIn(min = 48.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(monthName(month), Modifier.weight(1f, fill = false),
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
        .padding(start = 16.dp, top = 18.dp, bottom = 7.dp)) {
        // A timeline spanning years must not show bare month names.
        Text(tr(if (month.year == currentYear) name else "${month.year}年$name",
                if (month.year == currentYear) name else "${month.year}年$name",
                month.month.getDisplayName(TextStyle.FULL, uiLocale()) +
                    if (month.year == currentYear) "" else " ${month.year}"),
            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold)
        Spacer(Modifier.height(4.dp))
        Box(Modifier.width(30.dp).height(3.5.dp)
            .background(JournalStyle.today, CircleShape))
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
                filled -> ink.onSurface
                else -> ink.onSurfaceVariant.copy(alpha = .72f)
            })
    }
}

// Continuous calendar: months scroll vertically in the journal list, one
// heading item plus one item per week, so the sticky title can follow the
// week actually on screen. Item 0 is the masthead spacer and item 1 the
// sticky weekday row in Journal; month items start at 2.
// The calendar stops at the current month: it scrolls forward into future
// months but never back into past ones. Older entries stay reachable from
// the timeline and search.
internal val calendarStartMonth: YearMonth = YearMonth.now()
private const val calendarMonthCount = 100 * 12

private fun monthWeeks(month: YearMonth): Int =
    (month.atDay(1).dayOfWeek.value % 7 + month.lengthOfMonth() + 6) / 7

private val calendarMonthOffsets: IntArray by lazy {
    val offsets = IntArray(calendarMonthCount + 1)
    for (i in 0 until calendarMonthCount)
        offsets[i + 1] = offsets[i] + 1 + monthWeeks(calendarStartMonth.plusMonths(i.toLong()))
    offsets
}

internal fun calendarScrollIndex(month: YearMonth): Int {
    val index = ((month.year - calendarStartMonth.year) * 12 +
        month.monthValue - calendarStartMonth.monthValue).coerceIn(0, calendarMonthCount - 1)
    return 2 + calendarMonthOffsets[index]
}

internal fun calendarMonthAtItem(itemIndex: Int): YearMonth {
    val at = (itemIndex - 2).coerceIn(0, calendarMonthOffsets[calendarMonthCount] - 1)
    var low = 0
    var high = calendarMonthCount - 1
    while (low < high) {
        val mid = (low + high + 1) / 2
        if (calendarMonthOffsets[mid] <= at) low = mid else high = mid - 1
    }
    return calendarStartMonth.plusMonths(low.toLong())
}

@Composable
internal fun WeekdayRow() {
    val locale = uiLocale()
    val colors = MaterialTheme.colorScheme
    // Sticky weekday bar with a soft fade beneath it: scrolling months
    // dissolve under the bar instead of being hard-clipped by it.
    Column(Modifier.fillMaxWidth().background(colors.surface)) {
    Row(Modifier.fillMaxWidth()
        .padding(start = 13.dp, end = 13.dp, top = 7.dp, bottom = 2.dp)) {
        repeat(7) { n ->
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                val name = DayOfWeek.of(if (n == 0) 7 else n).getDisplayName(TextStyle.SHORT, locale)
                val title = if (LocalDensity.current.fontScale > 1.3f) "日一二三四五六"[n].toString()
                    else "周" + "日一二三四五六"[n]
                Text(tr(title, title, name),
                    maxLines = 1, style = MaterialTheme.typography.labelMedium,
                    color = if (n == 0 || n == 6) JournalStyle.today
                        else colors.onSurfaceVariant.copy(alpha = .82f),
                    fontWeight = FontWeight.SemiBold)
            }
        }
    }
    Spacer(Modifier.height(6.dp))
    HorizontalDivider(Modifier.padding(horizontal = 13.dp), thickness = JournalStyle.rule,
        color = colors.outlineVariant.copy(alpha = .5f))
    Spacer(Modifier.height(8.dp))
    }
}

internal fun LazyListScope.calendarMonths(
    today: LocalDate, days: Map<LocalDate, List<Entry>>,
    store: Store, face: Dp, marked: LocalDate?, open: (LocalDate) -> Unit,
    quick: (LocalDate) -> Unit
) {
    items(calendarMonthOffsets[calendarMonthCount],
        key = { "cal-$it" },
        contentType = { at ->
            val month = calendarMonthAtItem(at + 2)
            if (at == calendarMonthOffsets[(month.year - calendarStartMonth.year) * 12 +
                    month.monthValue - calendarStartMonth.monthValue]) "month" else "week"
        }) { at ->
        val month = calendarMonthAtItem(at + 2)
        val monthIndex = (month.year - calendarStartMonth.year) * 12 +
            month.monthValue - calendarStartMonth.monthValue
        val within = at - calendarMonthOffsets[monthIndex]
        if (within == 0) {
            MonthHeading(month, today.year)
        } else {
            CalendarWeek(month, within - 1, today, days, store, face, marked, open, quick)
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun CalendarWeek(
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
    Row(Modifier.fillMaxWidth().padding(horizontal = 13.dp)) {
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
                        .padding(start = 2.dp, end = 2.dp, bottom = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    DateNumber(date, today, entries.isNotEmpty(), chosen)
                    Spacer(Modifier.height(2.dp))
                    Postage(date, entries, store, Modifier.width(face))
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
internal fun MonthSheet(initial: YearMonth, dismiss: () -> Unit, select: (YearMonth) -> Unit) {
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
                    minValue = 1
                    maxValue = 9999
                    wrapSelectorWheel = false
                    setOnValueChangedListener { _, _, next -> year = next }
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
            }, update = { if (it.value != month) it.value = month },
                modifier = Modifier.width(100.dp).height(174.dp))
        }
    }
}
